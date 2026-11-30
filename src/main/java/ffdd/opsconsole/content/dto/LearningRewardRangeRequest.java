package ffdd.opsconsole.content.dto;

import java.math.BigDecimal;

public record LearningRewardRangeRequest(BigDecimal min, BigDecimal max, String reason, Long expectedRevision) {}
