package ffdd.opsconsole.platform.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditConfirmCategory;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditMechanismParam;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationHistory;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationStats;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationTicket;
import ffdd.opsconsole.shared.admin.AdminIdentities.Identity;
import ffdd.opsconsole.shared.audit.AuditStatsSummaryResponse;
import java.util.List;

public final class AuditOperationReads {
    private AuditOperationReads() {}

    public record OverviewSummary(AuditOperationStats stats, List<AuditMechanismParam> mechanismParams,
                                  List<AuditConfirmCategory> confirmCategories, AuditStatsSummaryResponse auditSummary) {}

    public record PendingSummary(int total, int sosCount, String asOf, List<PendingItem> items) {}

    public record Bell(int total, @JsonInclude(JsonInclude.Include.ALWAYS) AuditOperationTicket oldest) {}

    public record PendingPage(int total, int pageNum, int pageSize, List<AuditOperationTicket> records,
                              int pendingCount, int mineCount, int sosCount, int fundCount) {}

    public record HistoryPage(int total, int pageNum, int pageSize, List<AuditOperationTicket> records,
                              List<AuditOperationHistory> operationHistory) {}

    public record PendingItem(String id, String action, String obj, String objDisplayName, String operator,
                              String operatorRole, String type, boolean amplifies, boolean sos, String ts,
                              boolean mine, String roleGate, String status, String operationCode, String ruleTaskAction,
                              boolean retiredOperation, boolean canApprove, boolean canReject,
                              Identity operatorIdentity, Identity objIdentity,
                              @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode proposedAlias) {}

    public record Detail(AuditOperationTicket ticket, List<AuditOperationHistory> history) {}
}
