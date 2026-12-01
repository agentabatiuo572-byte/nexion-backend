package ffdd.opsconsole.bi.application;

import ffdd.opsconsole.bi.mapper.BiReportMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Slf4j
public class BiExportApprovalRetirement implements ApplicationRunner {
    static final String NETWORK_TREE_NOTE = "下载链接 24 小时内有效";

    private final BiReportMapper reports;
    private final AuditLogService auditLog;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        for (var pending : reports.pendingConfirmations()) {
            if (!pending.snapshotAvailable()) {
                log.warn("B173 cannot release BI report {} without its original snapshot", pending.reportId());
                continue;
            }
            if (reports.retirePendingConfirmation(pending.reportId(), pending.status()) == 1) {
                auditLog.recordRequired(AuditLogWriteRequest.builder()
                        .action("L_BI_REPORT_AUTO_RELEASED_B173")
                        .resourceType("BI_REPORT")
                        .resourceId(pending.reportId())
                        .bizNo(pending.reportId())
                        .actorType("SYSTEM")
                        .actorUsername("system")
                        .result("SUCCESS")
                        .detail(Map.of("fromStatus", pending.status(), "status", "READY",
                                "reason", "B173 规则变更自动放行"))
                        .build());
            }
        }
        reports.replaceRetiredNetworkTreeNote(NETWORK_TREE_NOTE);
    }
}
