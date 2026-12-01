package ffdd.opsconsole.bi.domain;

import java.util.List;

public record BiReportPage(
        long total,
        long pageNum,
        long pageSize,
        List<BiReportView> records) {
}
