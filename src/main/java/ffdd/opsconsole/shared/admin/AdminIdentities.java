package ffdd.opsconsole.shared.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import ffdd.opsconsole.auth.infrastructure.AdminEntity;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** A read-local directory. Callers decide which references the current viewer may see. */
@Service
@RequiredArgsConstructor
public class AdminIdentities {
    private final JdbcTemplate jdbc;

    public record Identity(String account, String displayName,
                           @JsonInclude(JsonInclude.Include.ALWAYS) String alias) {}

    private record Account(Identity identity, LocalDateTime createdAt, LocalDateTime usernameSince) {}

    public static Directory fromAccounts(List<? extends AdminEntity> accounts) {
        Directory result = new Directory();
        for (var row : accounts) {
            if (Integer.valueOf(1).equals(row.getIsDeleted())) continue;
            var name = row.getNickname();
            var identity = new Identity(row.getUsername(),
                    (name == null || name.isEmpty() ? row.getUsername() : name).trim(), row.getAlias());
            result.ids.put(row.getId(), identity);
            result.names.put(identity.account(), new Account(identity, row.getCreatedAt(), row.getUsernameSince()));
        }
        return result;
    }

    public Directory load() {
        return jdbc.query("""
                SELECT id,username,COALESCE(NULLIF(nickname,''),username) AS display_name,
                       `alias`,created_at,username_since FROM nx_admin WHERE is_deleted=0
                """, rows -> {
            Directory result = new Directory();
            while (rows.next()) {
                var identity = new Identity(rows.getString("username"), rows.getString("display_name").trim(),
                        rows.getString("alias"));
                result.ids.put(rows.getLong("id"), identity);
                result.names.put(identity.account(), new Account(identity,
                        rows.getObject("created_at", LocalDateTime.class), rows.getObject("username_since", LocalDateTime.class)));
            }
            return result;
        });
    }

    public static final class Directory {
        private static final Set<String> SYSTEM_NAMES = Set.of(
                "authenticated-admin", "system", "system_migration", "migration", "scheduler", "unassigned", "anonymous", "unknown");
        private final Map<Long, Identity> ids = new HashMap<>();
        private final Map<String, Account> names = new HashMap<>();

        public Identity byId(Number id) {
            return id == null ? null : ids.get(id.longValue());
        }

        public Identity resolveActor(Number id, String username, LocalDateTime at) {
            if (username != null && (username.startsWith("user:") || (id == null && username.contains("*")))) return null;
            var person = resolve(id, username, at);
            if (person == null) return null;
            return new Identity(AdminActorResolver.maskPhone(person.account()),
                    AdminActorResolver.maskPhone(person.displayName()), person.alias());
        }

        public Identity resolve(Number id, String username, LocalDateTime at) {
            if (id != null) return byId(id);
            if (username == null || username.isBlank() || username.contains("*")
                    || SYSTEM_NAMES.contains(username.toLowerCase(java.util.Locale.ROOT))) return null;
            var account = names.get(username);
            if (account == null || (at != null && (account.createdAt() == null || at.isBefore(account.createdAt())))) return null;
            if (account.usernameSince() != null && (at == null || !at.isAfter(account.usernameSince()))) return null;
            return account.identity();
        }
    }
}
