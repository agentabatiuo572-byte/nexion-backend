package ffdd.opsconsole.overview.web;

import ffdd.opsconsole.overview.application.DailyReportService;
import ffdd.opsconsole.overview.application.DailyReportService.ExportRequest;
import ffdd.opsconsole.overview.application.DailyReportService.RemarkAction;
import ffdd.opsconsole.overview.application.DailyReportService.RemarkRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/overview/daily-report")
public class DailyReportController {
    private final DailyReportService reports;

    @GetMapping
    public ResponseEntity<ApiResult<?>> daily(@RequestParam(required=false) String from,
                                             @RequestParam(required=false) String to) {
        return response(reports.daily(from,to));
    }

    @GetMapping("/remarks")
    public ApiResult<?> remarks() {
        return reports.remarks();
    }

    @PostMapping("/remarks")
    public ResponseEntity<ApiResult<?>> create(@RequestHeader(value="Idempotency-Key",required=false) String key,
                                               @RequestBody(required=false) RemarkRequest request) {
        return response(reports.mutate(RemarkAction.CREATE,null,key,request));
    }

    @PutMapping("/remarks/{id}")
    public ResponseEntity<ApiResult<?>> update(@PathVariable long id,
                                               @RequestHeader(value="Idempotency-Key",required=false) String key,
                                               @RequestBody(required=false) RemarkRequest request) {
        return response(reports.mutate(RemarkAction.UPDATE,id,key,request));
    }

    @DeleteMapping("/remarks/{id}")
    public ResponseEntity<ApiResult<?>> delete(@PathVariable long id,
                                               @RequestHeader(value="Idempotency-Key",required=false) String key,
                                               @RequestParam(required=false) Long version) {
        return response(reports.mutate(RemarkAction.DELETE,id,key,new RemarkRequest(null,null,null,null,version)));
    }

    @PostMapping("/exports")
    public ResponseEntity<ApiResult<?>> export(@RequestHeader(value="Idempotency-Key",required=false) String key,
                                               @RequestBody(required=false) ExportRequest request) {
        return response(reports.export(key,request));
    }

    private ResponseEntity<ApiResult<?>> response(ApiResult<?> result) {
        return ResponseEntity.status(result.getCode() == 0 ? 200 : result.getCode()).body(result);
    }
}
