package ffdd.opsconsole.treasury.application;

import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.treasury.mapper.TreasuryLedgerMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Publish complete storage dates only. Requests read the open business day directly. */
@Component
@RequiredArgsConstructor
public class WalletFlowRollupScheduler {
    private final TreasuryLedgerMapper mapper;

    @Scheduled(fixedDelay = 60000, initialDelay = 1000)
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public void refresh() {
        var asOf = mapper.lockWalletFlowState();
        var calendar = BusinessCalendar.legacy();
        var until = calendar.storageStart(calendar.dateAtStorage(asOf)).toLocalDate();
        var from = mapper.validWalletDaysUntil();
        if (from == null || !from.equals(until)) {
            // Use a plain consistent read: refreshing statistics must not lock the live payment rows.
            var rows = mapper.readWalletDays(from, until);
            mapper.clearWalletDays(from);
            for (int i = 0; i < rows.size(); i += 1000) {
                mapper.writeWalletDays(rows.subList(i, Math.min(i + 1000, rows.size())));
            }
        }
        mapper.publishWalletDays(until, asOf);
    }
}
