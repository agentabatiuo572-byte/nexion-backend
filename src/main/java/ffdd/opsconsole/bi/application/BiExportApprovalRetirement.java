package ffdd.opsconsole.bi.application;

import ffdd.opsconsole.bi.domain.BiReportRepository;
import ffdd.opsconsole.bi.mapper.BiReportMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
public class BiExportApprovalRetirement implements ApplicationRunner {
    static final String NETWORK_TREE_NOTE = "下载链接 24 小时内有效";
    private static final String OLD_NETWORK_TREE_NOTE = "待另一管理员审批放行；下载链接 24 小时内有效";
    private static final String ORIGINAL_SNAPSHOT_MISSING = "BI_REPORT_ORIGINAL_SNAPSHOT_MISSING";
    private static final int PAGE_SIZE = 100;

    private final BiReportMapper reports;
    private final BiReportRepository repository;
    private final AuditLogService auditLog;
    private final PlatformTransactionManager transactions;

    @Override
    public void run(ApplicationArguments args) {
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        for (String status : List.of("PENDING_CONFIRM", "PENDING_SPLIT_CONFIRM")) {
            long afterId = 0;
            while (true) {
                var page = reports.pendingConfirmations(status, afterId, PAGE_SIZE);
                for (var pending : page) {
                    transaction.executeWithoutResult(tx -> convert(pending, status));
                }
                if (page.size() < PAGE_SIZE) break;
                afterId = page.get(page.size() - 1).id();
            }
        }

        String afterReportId = "";
        while (true) {
            var page = reports.networkTreeNoteCandidates(afterReportId, OLD_NETWORK_TREE_NOTE, PAGE_SIZE);
            List<Long> ids = page.stream()
                    .filter(BiReportMapper.NetworkTreeNoteCandidate::needsReplacement)
                    .map(BiReportMapper.NetworkTreeNoteCandidate::id)
                    .toList();
            if (!ids.isEmpty()) {
                transaction.executeWithoutResult(tx ->
                        reports.replaceRetiredNetworkTreeNotes(ids, OLD_NETWORK_TREE_NOTE, NETWORK_TREE_NOTE));
            }
            if (page.size() < PAGE_SIZE) break;
            afterReportId = page.get(page.size() - 1).reportId();
        }
    }

    private void convert(BiReportMapper.PendingConfirmation pending, String status) {
        boolean hasSnapshot = repository.hasSnapshot(pending.reportId());
        String nextStatus = hasSnapshot ? "READY" : "FAILED";
        if (reports.retirePendingConfirmation(pending.id(), status, nextStatus,
                hasSnapshot ? null : ORIGINAL_SNAPSHOT_MISSING) != 1) {
            return;
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("fromStatus", status);
        detail.put("status", nextStatus);
        detail.put("reason", "B173 规则变更自动放行");
        if (!hasSnapshot) {
            detail.put("errorCode", ORIGINAL_SNAPSHOT_MISSING);
            detail.put("failureReason", "原导出文件缺失，需要重新导出");
        }
        auditLog.recordRequired(AuditLogWriteRequest.builder()
                .action("L_BI_REPORT_AUTO_RELEASED_B173")
                .resourceType("BI_REPORT")
                .resourceId(pending.reportId())
                .bizNo(pending.reportId())
                .actorType("SYSTEM")
                .actorUsername("system")
                .result(hasSnapshot ? "SUCCESS" : "FAILED")
                .detail(detail)
                .build());
    }
}
