package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.platform.mapper.AuditOperationTicketMapper;
import ffdd.opsconsole.platform.mapper.AuditOperationTicketMapper.RetiredBiApprovalTicket;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@PrimaryOnly
@RequiredArgsConstructor
class BiApprovalTicketRetirement implements ApplicationRunner {
    private static final int PAGE_SIZE = 100;
    private static final String REASON = "数据导出不再审批";

    private final AuditOperationTicketMapper tickets;
    private final AuditObjectLockMapper locks;
    private final AuditLogService auditLog;
    private final PlatformTransactionManager transactions;

    @Override
    public void run(ApplicationArguments args) {
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        long afterId = 0;
        while (true) {
            var page = tickets.pendingRetiredBiApprovals(afterId, PAGE_SIZE);
            for (var ticket : page) {
                transaction.executeWithoutResult(tx -> close(ticket));
            }
            if (page.size() < PAGE_SIZE) return;
            afterId = page.get(page.size() - 1).id();
        }
    }

    private void close(RetiredBiApprovalTicket ticket) {
        if (tickets.rejectRetiredBiApproval(ticket.id(), REASON) != 1) return;
        locks.deleteBiReportLocks(ticket.operationId());
        auditLog.recordRequired(AuditLogWriteRequest.builder()
                .action("A2_OPERATION_REJECTED")
                .resourceType("A2_OPERATION")
                .resourceId(ticket.operationId())
                .bizNo(ticket.operationId())
                .actorType("SYSTEM")
                .actorUsername("system")
                .result("SUCCESS")
                .detail(Map.of("operationId", ticket.operationId(), "domain", "L", "op", "l5_task_approve",
                        "status", "rejected", "reason", REASON, "ruleChange", "B173"))
                .build());
    }
}
