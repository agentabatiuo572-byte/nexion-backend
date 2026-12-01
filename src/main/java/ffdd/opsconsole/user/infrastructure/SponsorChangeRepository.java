package ffdd.opsconsole.user.infrastructure;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SponsorChangeRepository {
    private static final String USER_FIELDS = "id,sponsor_user_id,referral_code,nickname,phone,country_code,status,v_rank,sandbox,is_deleted";
    private static final String PROJECTION = """
            INSERT INTO nx_team_member
              (user_id,member_user_id,member_no,nickname,v_rank,level,volume,created_at,updated_at,is_deleted)
            SELECT ?,u.id,CONCAT('U',LPAD(u.id,GREATEST(8,CHAR_LENGTH(CAST(u.id AS CHAR))),'0')),
                   LEFT(COALESCE(NULLIF(u.nickname,''),CONCAT('User ',u.id)),64),
                   COALESCE(NULLIF(UPPER(u.v_rank),''),'V0'),?,0,NOW(),NOW(),0
            FROM nx_user u WHERE u.id=? AND u.is_deleted=0
            ON DUPLICATE KEY UPDATE level=VALUES(level),member_no=VALUES(member_no),nickname=VALUES(nickname),
                v_rank=VALUES(v_rank),is_deleted=0,updated_at=NOW()
            """;
    private static final RowMapper<Member> MEMBER = (r, n) -> new Member(r.getLong("id"),
            r.getObject("sponsor_user_id", Long.class), r.getString("referral_code"), r.getString("nickname"),
            r.getString("phone"), r.getString("country_code"), r.getString("status"), r.getString("v_rank"),
            r.getObject("sandbox", Integer.class), r.getInt("is_deleted") != 0);

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public SponsorChangeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    public void lockGraph() {
        jdbc.queryForObject("SELECT id FROM nx_sponsor_graph_mutex WHERE id=1 FOR UPDATE", Integer.class);
    }

    public Member member(long id) {
        return jdbc.query("SELECT " + USER_FIELDS + " FROM nx_user WHERE id=?", MEMBER, id)
                .stream().findFirst().orElse(null);
    }

    public List<Member> byCode(String code) {
        return jdbc.query("SELECT " + USER_FIELDS + " FROM nx_user"
                + " WHERE REPLACE(UPPER(TRIM(referral_code)),'-','')=? AND is_deleted=0 ORDER BY id LIMIT 2", MEMBER, code);
    }

    public List<Member> byPhone(String country, String phone, int sandbox) {
        return jdbc.query("SELECT " + USER_FIELDS + " FROM nx_user WHERE country_code IN (?,?)"
                + " AND phone=? AND sandbox=? AND is_deleted=0 ORDER BY id LIMIT 2",
                MEMBER, country, country.substring(1), phone, sandbox);
    }

    public List<Member> children(Collection<Long> parents) {
        return named.query("SELECT " + USER_FIELDS + " FROM nx_user WHERE sponsor_user_id IN (:parents) ORDER BY id",
                Map.of("parents", parents), MEMBER);
    }

    public void lockMembers(Collection<Long> ids) {
        named.queryForList("SELECT id FROM nx_user WHERE id IN (:ids) ORDER BY id FOR UPDATE", Map.of("ids", ids), Long.class);
    }

    public List<DirectEdge> currentDirectEdges(Collection<Long> childIds) {
        return named.query("SELECT user_id,member_user_id FROM nx_team_member WHERE member_user_id IN (:ids)"
                        + " AND level=1 AND is_deleted=0", Map.of("ids", childIds),
                (r, n) -> new DirectEdge(r.getLong(1), r.getLong(2)));
    }

    public String binaryLeg(long owner, long root) {
        return jdbc.query("SELECT leg FROM nx_binary_leg_assignment WHERE owner_user_id=? AND member_user_id=?",
                (r, n) -> r.getString(1), owner, root).stream().findFirst().orElse(null);
    }

    public void lockAdvisor(long id) {
        jdbc.query("SELECT id FROM nx_admin WHERE id=? FOR UPDATE", (r,n) -> r.getLong(1), id);
    }

    public AdvisorAccount advisor(long id) {
        return jdbc.query("""
                SELECT COALESCE(NULLIF(a.nickname,''),a.username) name,
                       (a.status=1 AND a.is_deleted=0) active, COALESCE(profile.busy,0) paused,
                       (SELECT COUNT(*) FROM nx_support_agent_user_assignment binding
                        WHERE binding.agent_admin_id=a.id AND binding.status='ACTIVE'
                          AND binding.is_deleted=0 AND binding.ends_at IS NULL) bound_count
                FROM nx_admin a LEFT JOIN nx_support_agent_profile profile
                  ON profile.admin_id=a.id AND profile.is_deleted=0 WHERE a.id=?
                """, (r,n) -> new AdvisorAccount(r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getLong(4)), id)
                .stream().findFirst().orElse(null);
    }

    public void move(Member subject, Member target) {
        int updated = jdbc.update("UPDATE nx_user SET sponsor_user_id=?,sponsor_code=?,updated_at=NOW() WHERE id=? AND is_deleted=0",
                target.id(), target.referralCode(), subject.id());
        if (updated != 1) throw new IllegalStateException("SPONSOR_SUBJECT_UPDATE_FAILED");
        jdbc.update("UPDATE nx_sponsorship SET sponsor_user_id=?,sponsor_code=?,updated_at=NOW() WHERE user_id=? AND is_deleted=0",
                target.id(), target.referralCode(), subject.id());
    }

    public void replaceClosure(List<Object[]> obsolete, List<Object[]> crossEdges, List<Object[]> selves) {
        if (!obsolete.isEmpty()) jdbc.batchUpdate("UPDATE nx_team_member SET is_deleted=1,updated_at=NOW()"
                + " WHERE user_id=? AND member_user_id=? AND is_deleted=0", obsolete);
        if (!crossEdges.isEmpty()) jdbc.batchUpdate(PROJECTION, crossEdges);
        if (!selves.isEmpty()) {
            String selfProjection = PROJECTION.substring(0, PROJECTION.indexOf("ON DUPLICATE KEY")) + """
                    ON DUPLICATE KEY UPDATE level=IF(nx_team_member.is_deleted=1,0,nx_team_member.level),
                      v_rank=IF(nx_team_member.is_deleted=1,VALUES(v_rank),nx_team_member.v_rank),
                      updated_at=IF(nx_team_member.is_deleted=1,NOW(),nx_team_member.updated_at),is_deleted=0
                    """;
            jdbc.batchUpdate(selfProjection, selves);
        }
    }

    public LocalDateTime effectiveTime() {
        return jdbc.queryForObject("SELECT NOW(6)", LocalDateTime.class);
    }

    public void freezeBinaryHistory(List<Object[]> rows) {
        if (!rows.isEmpty()) jdbc.batchUpdate("""
                INSERT INTO nx_sponsor_change_f3_boundary
                    (owner_user_id,order_user_id,effective_at,before_root_id,before_leg) VALUES(?,?,?,?,?)
                """, rows);
    }

    public void keepRegistrationSponsor(long subject, Long oldSponsor) {
        jdbc.update("""
                INSERT IGNORE INTO nx_sponsor_change_registration_origin(member_user_id,original_sponsor_user_id)
                VALUES (?,?)
                """, subject, oldSponsor);
    }

    public record Member(long id, Long parent, String referralCode, String nickname, String phone, String countryCode,
                         String status, String rank, Integer sandbox, boolean deleted) {
        public String userNo() { return "U" + String.format(java.util.Locale.ROOT, "%08d", id); }
        public boolean active() { return !deleted && "ACTIVE".equals(status); }
        public boolean deregistered() { return "DISABLED".equals(status); }
    }

    public record DirectEdge(long owner, long member) { }
    public record AdvisorAccount(String name, boolean active, boolean paused, long boundCount) { }
}
