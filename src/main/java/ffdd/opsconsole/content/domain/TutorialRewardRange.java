package ffdd.opsconsole.content.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Optional;

public record TutorialRewardRange(BigDecimal min, BigDecimal max, long revision) {
    public static final String CONFIG_KEY = "learning.course.reward_range";
    private static final TutorialRewardRange DEFAULT = new TutorialRewardRange(BigDecimal.ONE, BigDecimal.valueOf(200));
    private static final ObjectMapper JSON = new ObjectMapper();

    public TutorialRewardRange(BigDecimal min, BigDecimal max) {
        this(min, max, 1);
    }

    public static TutorialRewardRange fromConfig(Optional<String> stored) {
        if (stored.isEmpty()) return DEFAULT;
        try {
            TutorialRewardRange range = JSON.readValue(stored.get(), TutorialRewardRange.class);
            if (range == null) throw new IllegalStateException("LEARNING_REWARD_RANGE_CONFIG_INVALID");
            return range;
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("LEARNING_REWARD_RANGE_CONFIG_INVALID", invalid);
        }
    }

    public boolean contains(BigDecimal amount) {
        return amount != null && amount.compareTo(min) >= 0 && amount.compareTo(max) <= 0;
    }

    public boolean widens(TutorialRewardRange current) {
        return min.compareTo(current.min) < 0 || max.compareTo(current.max) > 0;
    }
}
