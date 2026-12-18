package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.auth.mapper.AdminMapper;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class D1MakerNameService {
    private final AdminMapper admins;

    public Map<String, Object> page(Map<String, Object> page, String... rowKeys) {
        var sections = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (String key : rowKeys) {
            @SuppressWarnings("unchecked")
            var rows = (List<Map<String, Object>>) page.get(key);
            if (rows != null && !rows.isEmpty()) sections.put(key, rows);
        }
        if (sections.isEmpty()) return page;

        var names = names(sections.values().stream().flatMap(List::stream));
        var result = new LinkedHashMap<>(page);
        sections.forEach((key, rows) -> result.put(key, rows.stream().map(row -> withName(row, names)).toList()));
        return result;
    }

    public List<Map<String, Object>> rows(List<Map<String, Object>> rows) {
        var names = names(rows.stream());
        return rows.stream().map(row -> withName(row, names)).toList();
    }

    public Map<String, Object> detail(Map<String, Object> row) {
        return withName(row, names(Stream.of(row)));
    }

    private Map<Long, AdminIdentities.Identity> names(Stream<Map<String, Object>> rows) {
        var ids = rows.map(D1MakerNameService::makerId).filter(Objects::nonNull).distinct().toList();
        var names = new HashMap<Long, AdminIdentities.Identity>();
        if (ids.isEmpty()) return names;

        for (var identity : admins.findIdentitiesByIds(ids)) {
            String name = StringUtils.hasText(identity.displayName()) ? identity.displayName() : identity.username();
            if (StringUtils.hasText(name)) {
                names.put(identity.id(), new AdminIdentities.Identity(AdminActorResolver.maskPhone(identity.username()),
                        AdminActorResolver.maskPhone(name.strip()), identity.alias()));
            }
        }
        return names;
    }

    private static Map<String, Object> withName(Map<String, Object> row, Map<Long, AdminIdentities.Identity> names) {
        if (!row.containsKey("makerId")) return row;
        var result = new LinkedHashMap<>(row);
        var identity = names.get(makerId(row));
        result.put("makerName", identity == null ? null : identity.displayName());
        result.put("makerIdentity", identity);
        return result;
    }

    private static Long makerId(Map<String, Object> row) {
        Object id = row.get("makerId");
        return id == null ? null : Long.valueOf(id.toString());
    }
}
