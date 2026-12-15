package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.ImportantNoticeTemplateEntity;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface ImportantNoticeTemplateMapper extends BaseMapper<ImportantNoticeTemplateEntity> {
    String TEMPLATE = """
            SELECT t.event_key eventKey, t.category, t.enabled, t.content_json contentJson,
                   t.target_type targetType, t.im_tool imTool, t.im_link imLink, t.page_route pageRoute,
                   t.valid_days validDays, t.version, t.enabled_at enabledAt, t.updated_by updatedBy,
                   COALESCE(NULLIF(TRIM(a.nickname), ''), a.username) updatedByName,
                   a.username updatedByUsername, t.updated_at updatedAt
              FROM nx_important_notice_template t
              LEFT JOIN nx_admin a ON a.id=t.updated_by AND a.is_deleted=0
            """;

    @Select(TEMPLATE + """
             ORDER BY FIELD(t.event_key, 'VRANK_V1','VRANK_V2','VRANK_V3','VRANK_V4',
                            'VRANK_V5','VRANK_V6','VRANK_V7','VRANK_V8','FIRST_PURCHASE',
                            'FIRST_WITHDRAWAL','WITHDRAWAL_FROZEN','PURCHASE_REVIEW')
            """)
    List<ImportantNoticeTemplateEntity> templates();

    @Select(TEMPLATE + " WHERE t.event_key=#{eventKey} FOR UPDATE OF t")
    ImportantNoticeTemplateEntity lock(@Param("eventKey") String eventKey);

    record Counts(String eventKey, long generatedUsers, long shownUsers, long actedUsers) {}

    @Select("""
            <script>
            SELECT event_key eventKey, COUNT(DISTINCT user_id) generatedUsers,
                   COUNT(DISTINCT CASE WHEN shown_at IS NOT NULL THEN user_id END) shownUsers,
                   COUNT(DISTINCT CASE WHEN acted_at IS NOT NULL THEN user_id END) actedUsers
              FROM nx_important_notice
             <if test="eventKey != null">WHERE event_key=#{eventKey}</if>
             GROUP BY event_key
            </script>
            """)
    List<Counts> counts(@Param("eventKey") String eventKey);

    @Update("""
            UPDATE nx_important_notice_template
               SET enabled_at=IF(enabled=0 AND #{enabled}=1, NOW(6), enabled_at),
                   enabled=#{enabled}, content_json=#{contentJson}, target_type=#{targetType},
                   im_tool=#{imTool}, im_link=#{imLink}, page_route=#{pageRoute}, valid_days=#{validDays},
                   version=version+1, updated_by=#{actor}, updated_at=NOW(6)
             WHERE event_key=#{eventKey} AND version=#{version}
            """)
    int save(@Param("eventKey") String eventKey, @Param("version") long version,
             @Param("enabled") boolean enabled, @Param("contentJson") String contentJson,
             @Param("targetType") String targetType, @Param("imTool") String imTool,
             @Param("imLink") String imLink, @Param("pageRoute") String pageRoute,
             @Param("validDays") int validDays, @Param("actor") long actor);

    @Update("""
            UPDATE nx_important_notice SET status=IF(expires_at<=NOW(6), 'EXPIRED', 'VOID')
             WHERE event_key=#{eventKey} AND status='PENDING'
            """)
    int closePending(@Param("eventKey") String eventKey);
}
