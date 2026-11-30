package ffdd.opsconsole.content.domain;

import java.math.BigDecimal;

public record TutorialRewardRange(BigDecimal min, BigDecimal max, long revision) {
    public TutorialRewardRange(BigDecimal min, BigDecimal max) {
        this(min, max, 1);
    }

    public boolean contains(BigDecimal amount) {
        return amount != null && amount.compareTo(min) >= 0 && amount.compareTo(max) <= 0;
    }

    public boolean widens(TutorialRewardRange current) {
        return min.compareTo(current.min) < 0 || max.compareTo(current.max) > 0;
    }
}
