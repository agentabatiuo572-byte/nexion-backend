package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.ImportantNoticeEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface ImportantNoticeMapper extends BaseMapper<ImportantNoticeEntity> {
    record Template(String category, String content, int days, LocalDateTime processedAt) {}

    @Update("UPDATE nx_important_notice SET status='EXPIRED' WHERE status='PENDING' AND expires_at<=NOW(6)")
    int expire();

    @Select("SELECT event_key FROM nx_important_notice_template WHERE event_key='VRANK_V1' FOR UPDATE")
    String lockRankGroup();

    @Select("""
            SELECT category,content_json AS content,valid_days AS days,NOW(6) AS processedAt
              FROM nx_important_notice_template
             WHERE event_key=#{eventKey} AND enabled=1 AND enabled_at<=#{occurredAt} FOR UPDATE
            """)
    Template lockEnabled(@Param("eventKey") String eventKey, @Param("occurredAt") LocalDateTime occurredAt);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_important_notice WHERE event_key=#{eventKey} AND dedup_key=#{dedup})")
    boolean generated(@Param("eventKey") String eventKey, @Param("dedup") String dedup);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_important_notice WHERE user_id=#{userId} AND event_key LIKE 'VRANK%'
                       AND (occurred_at,source_id)>(#{occurredAt},#{sourceId}))
            """)
    boolean superseded(@Param("userId") long userId, @Param("occurredAt") LocalDateTime occurredAt,
                       @Param("sourceId") long sourceId);

    @Update("""
            UPDATE nx_important_notice SET status=IF(expires_at<=NOW(6),'EXPIRED','VOID')
             WHERE user_id=#{userId} AND status='PENDING' AND event_key LIKE 'VRANK%'
               AND (occurred_at,source_id)<(#{occurredAt},#{sourceId})
            """)
    int replaceOlder(@Param("userId") long userId, @Param("occurredAt") LocalDateTime occurredAt,
                     @Param("sourceId") long sourceId);

    @Insert("""
            INSERT INTO nx_notification
              (biz_no,user_id,type,priority,title,body,cta_label,cta_href,read_flag,
               push_status,push_attempts,pushed_at,created_at,updated_at,is_deleted)
            VALUES (#{no},#{userId},'system','normal',#{title},#{body},'','',0,'DELIVERED',0,NOW(),NOW(),NOW(),0)
            """)
    int notifyUser(@Param("no") String no, @Param("userId") long userId,
                   @Param("title") String title, @Param("body") String body);

    record Row(String noticeNo, String eventKey, LocalDateTime createdAt, LocalDateTime expiresAt,
               long sourceId, String sourceKey, String category, boolean enabled, String content,
               String targetType, String imTool, String imLink, String pageRoute) {}

    String SELECT_NOTICE = """
            SELECT n.notice_no,n.event_key,n.created_at,n.expires_at,n.source_id,n.source_key,
                   t.category,t.enabled,t.content_json AS content,t.target_type,t.im_tool,t.im_link,t.page_route
              FROM nx_important_notice n JOIN nx_important_notice_template t ON n.event_key=t.event_key
             WHERE n.user_id=#{userId}
            """;

    @Select(SELECT_NOTICE + """
             AND t.enabled=1 AND n.status='PENDING' AND n.expires_at>NOW(6)
             ORDER BY n.shown_at IS NULL DESC,t.category='FUNDS' DESC,n.occurred_at DESC,n.id DESC
            """)
    List<Row> pending(@Param("userId") long userId);

    @Select(SELECT_NOTICE + " AND n.notice_no=#{no} AND t.category='CONGRATS'")
    Row detail(@Param("userId") long userId, @Param("no") String no);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_important_notice WHERE user_id=#{userId} AND notice_no=#{no})")
    boolean owned(@Param("userId") long userId, @Param("no") String no);

    @Update("""
            UPDATE nx_important_notice SET acted_at=NOW(6),
                status=CASE WHEN status<>'PENDING' THEN status
                            WHEN expires_at<=NOW(6) THEN 'EXPIRED' ELSE 'ACTED' END
             WHERE user_id=#{userId} AND notice_no=#{no} AND acted_at IS NULL
            """)
    int acted(@Param("userId") long userId, @Param("no") String no);

    @Update("""
            UPDATE nx_important_notice SET shown_at=NOW(6)
             WHERE user_id=#{userId} AND notice_no=#{no} AND shown_at IS NULL
            """)
    int shown(@Param("userId") long userId, @Param("no") String no);
}
