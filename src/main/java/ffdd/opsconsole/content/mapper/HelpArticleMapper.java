package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.domain.SessionReplyTemplateView;
import ffdd.opsconsole.content.domain.SessionScriptView;
import ffdd.opsconsole.content.domain.SupportFaqView;
import ffdd.opsconsole.content.infrastructure.HelpArticleEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface HelpArticleMapper extends BaseMapper<HelpArticleEntity> {
    @Select("""
            SELECT article_code, title, version_no, reward_nex
              FROM nx_help_article
             WHERE article_code LIKE 'learn.%' AND is_deleted = 0 AND status <> 2
             ORDER BY id FOR SHARE
            """)
    List<HelpArticleEntity> currentCourseRewards();
    @Select("""
            SELECT article_code AS id, title AS scriptGroup, content AS text,
                   COALESCE(surface, '—') AS ctaPath,
                   CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
                   COALESCE(level, '全量用户') AS audience, updated_at AS updatedAt
              FROM nx_help_article
             WHERE article_code=#{scriptId} AND format='session_script' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    SessionScriptView lockSessionScript(@Param("scriptId") String scriptId);

    @Select("""
            SELECT article_code AS id, level AS type, content AS text,
                   CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
                   updated_at AS updatedAt
              FROM nx_help_article
             WHERE article_code=#{templateId} AND format='session_reply_template' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    SessionReplyTemplateView lockSessionReplyTemplate(@Param("templateId") String templateId);

    @Select("""
            SELECT *
              FROM nx_help_article
             WHERE article_code LIKE 'learn.%'
               AND BINARY SUBSTRING_INDEX(article_code, '.', -1) = BINARY #{courseId}
               AND is_deleted = 0
             LIMIT 1
             FOR UPDATE
            """)
    HelpArticleEntity lockLearningCourse(@Param("courseId") String courseId);

    @Update("""
            UPDATE nx_help_article
               SET featured = CASE WHEN article_code = #{articleCode} THEN 1 ELSE 0 END,
                   updated_at = #{now}
             WHERE is_deleted = 0 AND article_code LIKE 'learn.%'
            """)
    int selectSingleFeaturedLearningCourse(@Param("articleCode") String articleCode, @Param("now") LocalDateTime now);

    @Select("""
            SELECT
              article_code AS id,
              category,
              title AS question,
              content AS answer,
              CASE status WHEN 1 THEN 'PUBLISHED' ELSE 'DRAFT' END AS status,
              COALESCE(surface, 'Help Center') AS surface,
              CASE WHEN level IN ('zh-CN','en-US','vi-VN','id','ms','fil','ru','kk','uz') THEN level ELSE 'zh-CN' END AS language,
              COALESCE(sort_order, 0) AS sortOrder,
              COALESCE(version_no, 1) AS version,
              updated_at AS updatedAt, faq_translations_json AS translationsJson
            FROM nx_help_article
            WHERE is_deleted=0 AND format='faq'
            ORDER BY sort_order ASC, updated_at DESC, id DESC
            """)
    List<SupportFaqView> listFaqs();

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_help_article
             WHERE is_deleted=0 AND format='faq' AND status=1
               AND (level=#{language} OR (#{language} IN ('id','ms','fil','ru','kk','uz') AND level='en-US'))
               AND COALESCE(surface, 'Help Center')=#{surface}
               <if test="category != null and category != ''">AND LOWER(category)=LOWER(#{category})</if>
            </script>
            """)
    long countPublishedFaqs(@Param("language") String language, @Param("surface") String surface,
                            @Param("category") String category);

    @Select("""
            <script>
            SELECT article_code AS id, category, title AS question, content AS answer,
                   'PUBLISHED' AS status, COALESCE(surface, 'Help Center') AS surface,
                   level AS language, COALESCE(sort_order, 0) AS sortOrder,
                   COALESCE(version_no, 1) AS version, updated_at AS updatedAt, faq_translations_json AS translationsJson
              FROM nx_help_article
             WHERE is_deleted=0 AND format='faq' AND status=1
               AND (level=#{language} OR (#{language} IN ('id','ms','fil','ru','kk','uz') AND level='en-US'))
               AND COALESCE(surface, 'Help Center')=#{surface}
               <if test="category != null and category != ''">AND LOWER(category)=LOWER(#{category})</if>
             ORDER BY sort_order ASC, article_code ASC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SupportFaqView> listPublishedFaqPage(
            @Param("language") String language, @Param("surface") String surface,
            @Param("category") String category, @Param("offset") long offset, @Param("limit") int limit);

    @Select("""
            SELECT
              article_code AS id,
              category,
              title AS question,
              content AS answer,
              CASE status WHEN 1 THEN 'PUBLISHED' ELSE 'DRAFT' END AS status,
              COALESCE(surface, 'Help Center') AS surface,
              CASE WHEN level IN ('zh-CN','en-US','vi-VN','id','ms','fil','ru','kk','uz') THEN level ELSE 'zh-CN' END AS language,
              COALESCE(sort_order, 0) AS sortOrder,
              COALESCE(version_no, 1) AS version,
              updated_at AS updatedAt, faq_translations_json AS translationsJson
            FROM nx_help_article
            WHERE is_deleted=0 AND format='faq' AND article_code=#{faqId}
            LIMIT 1
            """)
    SupportFaqView findFaq(@Param("faqId") String faqId);

    @Select("SELECT COALESCE(MAX(sort_order),0) FROM nx_help_article WHERE is_deleted=0 AND format='faq'")
    int maxFaqSortOrder();

    @Update("""
            UPDATE nx_help_article
               SET title=#{question},
                   content=#{answer},
                   category=#{category},
                   surface=#{surface},
                   status=#{status},
                   level=#{language},
                   faq_translations_json=IF(#{language}='en-US',COALESCE(#{translations},faq_translations_json),NULL),
                   sort_order=#{sortOrder},
                   version_no=COALESCE(version_no, 1) + 1,
                   updated_at=#{now}
             WHERE article_code=#{faqId} AND format='faq' AND is_deleted=0
               AND status=#{expectedStatus} AND version_no=#{expectedVersion}
            """)
    int updateFaq(
            @Param("faqId") String faqId,
            @Param("category") String category,
            @Param("surface") String surface,
            @Param("question") String question,
            @Param("answer") String answer,
            @Param("status") int status,
            @Param("language") String language,
            @Param("sortOrder") int sortOrder,
            @Param("translations") String translations,
            @Param("expectedStatus") int expectedStatus,
            @Param("expectedVersion") int expectedVersion,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_help_article
               SET status=#{status}, version_no=COALESCE(version_no, 1) + 1, updated_at=#{now}
             WHERE article_code=#{faqId} AND format='faq' AND is_deleted=0
               AND status=#{expectedStatus} AND version_no=#{expectedVersion}
            """)
    int updateFaqStatus(
            @Param("faqId") String faqId,
            @Param("status") int status,
            @Param("expectedStatus") int expectedStatus,
            @Param("expectedVersion") int expectedVersion,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_help_article
               SET is_deleted=1, version_no=COALESCE(version_no, 1) + 1, updated_at=#{now}
             WHERE article_code=#{faqId} AND format='faq' AND is_deleted=0
               AND status=#{expectedStatus} AND version_no=#{expectedVersion}
            """)
    int deleteFaq(
            @Param("faqId") String faqId,
            @Param("expectedStatus") int expectedStatus,
            @Param("expectedVersion") int expectedVersion,
            @Param("now") LocalDateTime now);

    @Select("""
            SELECT
              article_code AS id,
              title AS scriptGroup,
              content AS text,
              COALESCE(surface, '—') AS ctaPath,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              COALESCE(level, '全量') AS audience,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_script'
            ORDER BY sort_order ASC, updated_at DESC, id DESC
            """)
    List<SessionScriptView> listSessionScripts();

    @Select("""
            <script>
            SELECT COUNT(1)
              FROM nx_help_article
             WHERE is_deleted=0 AND format='session_script'
             <if test='status != null'>
               AND status = CASE #{status} WHEN 'published' THEN 1 WHEN 'archived' THEN 2 ELSE 0 END
             </if>
             <if test='keyword != null'>
               AND (
                 article_code LIKE #{keyword}
                 OR title LIKE #{keyword}
                 OR content LIKE #{keyword}
                 OR COALESCE(level, '') LIKE #{keyword}
               )
             </if>
            </script>
            """)
    long countSessionScripts(@Param("status") String status, @Param("keyword") String keyword);

    @Select("""
            <script>
            SELECT
              article_code AS id,
              title AS scriptGroup,
              content AS text,
              COALESCE(surface, '—') AS ctaPath,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              COALESCE(level, '全量') AS audience,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_script'
             <if test='status != null'>
               AND status = CASE #{status} WHEN 'published' THEN 1 WHEN 'archived' THEN 2 ELSE 0 END
             </if>
             <if test='keyword != null'>
               AND (
                 article_code LIKE #{keyword}
                 OR title LIKE #{keyword}
                 OR content LIKE #{keyword}
                 OR COALESCE(level, '') LIKE #{keyword}
               )
             </if>
            ORDER BY sort_order ASC, updated_at DESC, id DESC
            LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<SessionScriptView> pageSessionScripts(
            @Param("status") String status,
            @Param("keyword") String keyword,
            @Param("pageSize") long pageSize,
            @Param("offset") long offset);

    @Select("""
            SELECT
              article_code AS id,
              title AS scriptGroup,
              content AS text,
              COALESCE(surface, '—') AS ctaPath,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              COALESCE(level, '全量') AS audience,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_script' AND article_code=#{scriptId}
            LIMIT 1
            """)
    SessionScriptView findSessionScript(@Param("scriptId") String scriptId);

    @Select("SELECT COALESCE(MAX(sort_order),0) FROM nx_help_article WHERE is_deleted=0 AND format=#{format}")
    int maxSortOrderByFormat(@Param("format") String format);

    @Update("""
            UPDATE nx_help_article
               SET status=#{status}, updated_at=#{now}
             WHERE article_code=#{scriptId} AND format='session_script' AND is_deleted=0
            """)
    int updateSessionScriptStatus(@Param("scriptId") String scriptId, @Param("status") int status, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_help_article
               SET level=#{audience}, updated_at=#{now}
             WHERE article_code=#{scriptId} AND format='session_script' AND is_deleted=0
            """)
    int updateSessionScriptAudience(@Param("scriptId") String scriptId, @Param("audience") String audience, @Param("now") LocalDateTime now);

    @Select("""
            SELECT
              article_code AS id,
              COALESCE(level, title, 'support') AS type,
              content AS text,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_reply_template'
            ORDER BY sort_order ASC, updated_at DESC, id DESC
            """)
    List<SessionReplyTemplateView> listSessionReplyTemplates();

    @Select("""
            <script>
            SELECT COUNT(1)
              FROM nx_help_article
             WHERE is_deleted=0 AND format='session_reply_template'
             <if test='type != null'>
               AND COALESCE(level, title, 'support') = #{type}
             </if>
             <if test='status != null'>
               AND status = CASE #{status} WHEN 'published' THEN 1 WHEN 'archived' THEN 2 ELSE 0 END
             </if>
             <if test='keyword != null'>
               AND (
                 article_code LIKE #{keyword}
                 OR content LIKE #{keyword}
                 OR COALESCE(level, title, '') LIKE #{keyword}
               )
             </if>
            </script>
            """)
    long countSessionReplyTemplates(
            @Param("type") String type,
            @Param("status") String status,
            @Param("keyword") String keyword);

    @Select("""
            <script>
            SELECT
              article_code AS id,
              COALESCE(level, title, 'support') AS type,
              content AS text,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_reply_template'
             <if test='type != null'>
               AND COALESCE(level, title, 'support') = #{type}
             </if>
             <if test='status != null'>
               AND status = CASE #{status} WHEN 'published' THEN 1 WHEN 'archived' THEN 2 ELSE 0 END
             </if>
             <if test='keyword != null'>
               AND (
                 article_code LIKE #{keyword}
                 OR content LIKE #{keyword}
                 OR COALESCE(level, title, '') LIKE #{keyword}
               )
             </if>
            ORDER BY sort_order ASC, updated_at DESC, id DESC
            LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<SessionReplyTemplateView> pageSessionReplyTemplates(
            @Param("type") String type,
            @Param("status") String status,
            @Param("keyword") String keyword,
            @Param("pageSize") long pageSize,
            @Param("offset") long offset);

    @Select("""
            SELECT
              article_code AS id,
              COALESCE(level, title, 'support') AS type,
              content AS text,
              CASE status WHEN 1 THEN 'published' WHEN 2 THEN 'archived' ELSE 'draft' END AS status,
              updated_at AS updatedAt
            FROM nx_help_article
            WHERE is_deleted=0 AND format='session_reply_template' AND article_code=#{templateId}
            LIMIT 1
            """)
    SessionReplyTemplateView findSessionReplyTemplate(@Param("templateId") String templateId);

    @Update("""
            UPDATE nx_help_article
               SET status=#{status}, updated_at=#{now}
             WHERE article_code=#{templateId} AND format='session_reply_template' AND is_deleted=0
            """)
    int updateSessionReplyTemplateStatus(@Param("templateId") String templateId, @Param("status") int status, @Param("now") LocalDateTime now);
}
