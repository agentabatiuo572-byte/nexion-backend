package ffdd.opsconsole.finance.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** One read batch only. A duplicate must reach the original cardinality check. */
final class SupportFundEvidenceRows {
    record Revision(String incarnation, long revision) {}

    private final List<Map<String,Object>> source;
    private final Function<Map<String,Object>, Object> key;
    private Map<Object, List<Map<String,Object>>> rows;

    SupportFundEvidenceRows(List<Map<String,Object>> source, Function<Map<String,Object>, Object> key) {
        this.source = source;
        this.key = key;
    }

    List<Map<String,Object>> matching(Object value) {
        // A direct-referral credit never needs the journal index. Build it only on a lookup.
        if (rows == null) {
            var indexed = new HashMap<Object, List<Map<String,Object>>>();
            for (var row : source) {
                indexed.computeIfAbsent(key.apply(row), ignored -> new ArrayList<>(1)).add(row);
            }
            rows = indexed;
        }
        return rows.getOrDefault(value, List.of());
    }
}
