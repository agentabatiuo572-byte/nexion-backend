package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.NotificationCampaignEntity;
import ffdd.opsconsole.content.domain.AppNotificationView;
import ffdd.opsconsole.content.domain.NotificationCampaignRepository;
import ffdd.opsconsole.content.domain.NotificationActionReceipt;
import ffdd.opsconsole.content.domain.NotificationEventFact;
import ffdd.opsconsole.content.domain.NotificationCampaignRepository.CampaignDeliveryFacts;
import ffdd.opsconsole.device.application.AppTaskAssignmentService;
import ffdd.opsconsole.device.mapper.AppTaskAssignmentMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;

public interface NotificationCampaignMapper extends BaseMapper<NotificationCampaignEntity> {
    @Select("""
            WITH delivery_links AS (
                SELECT DISTINCT JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.campaign_id')) campaign_no,
                       CAST(o.aggregate_id AS UNSIGNED) notification_id
                  FROM nx_event_outbox o
                 WHERE o.event_name = 'notification.delivered'
                   AND o.aggregate_type = 'NOTIFICATION'
                   AND o.is_server_authoritative = 1 AND o.schema_registered = 1
                   AND o.aggregate_id REGEXP '^[1-9][0-9]*$'
                   AND JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.notification_id')) = o.aggregate_id
            )
            SELECT c.campaign_no campaignNo, c.created_at campaignCreatedAt,
                   COUNT(n.id) linkedNotifications,
                   SUM(CASE WHEN n.pushed_at < #{asOf} THEN 1 ELSE 0 END) sentCount,
                   SUM(CASE WHEN n.pushed_at < #{asOf} AND n.read_flag = 1
                                  AND (n.read_at < #{asOf} OR n.read_at IS NULL)
                            THEN 1 ELSE 0 END) readCount,
                   SUM(CASE WHEN n.pushed_at < #{asOf} AND n.read_flag = 1
                                  AND n.read_at >= #{weekFrom} AND n.read_at < #{asOf}
                            THEN 1 ELSE 0 END) weeklyReadCount,
                   SUM(CASE WHEN n.pushed_at < #{asOf} AND n.read_flag = 1 AND n.read_at IS NULL
                            THEN 1 ELSE 0 END) undatedReadCount,
                   MIN(CASE WHEN n.pushed_at < #{asOf} THEN n.pushed_at END) firstSentAt,
                   MAX(CASE WHEN n.pushed_at < #{asOf} THEN n.pushed_at END) lastSentAt
              FROM nx_notification_campaign c
              LEFT JOIN delivery_links d ON d.campaign_no = c.campaign_no
              LEFT JOIN nx_notification n ON n.id = d.notification_id
             WHERE c.is_deleted = 0
             GROUP BY c.id, c.campaign_no, c.created_at
            """)
    List<CampaignDeliveryFacts> campaignDeliveryFacts(
            @Param("asOf") LocalDateTime asOf, @Param("weekFrom") LocalDateTime weekFrom);

    String APP_TEXT_TRIM_REGEX = AppNotificationView.APP_TEXT_TRIM_REGEX;
    String CHINESE_INTERFACE_ENABLED = """
            COALESCE((
                SELECT CASE WHEN JSON_VALID(config_value) THEN JSON_CONTAINS(config_value, JSON_QUOTE('zh')) ELSE 0 END
                  FROM nx_config_item
                 WHERE config_key = 'platform.experience.interface_languages' AND status = 1 AND is_deleted = 0
                 LIMIT 1
            ), 0)
            """;

    @Insert("""
            <script>
            INSERT INTO nx_notification (
                biz_no, user_id, type, priority, title, body, cta_label, cta_href,
                read_flag, push_status, push_attempts, next_push_at, created_at, updated_at, is_deleted)
            SELECT #{bizNo}, u.id, 'SYSTEM', 'critical',
                   LEFT(CASE LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))
            WHEN 'zh' THEN COALESCE(NULLIF(title.zh_value,''), '风险披露已更新，请重新确认')
            WHEN 'vi' THEN COALESCE(NULLIF(title.vi_value,''), 'Công bố rủi ro đã được cập nhật')
            ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(title.translations_json,
                     CONCAT('$.',JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1)))))),''),NULLIF(title.en_value,''),'Risk disclosure updated') END,128),
                   LEFT(REPLACE(REPLACE(CASE LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))
            WHEN 'zh' THEN COALESCE(NULLIF(body.zh_value,''), '{jurisdiction} 风险披露已更新至 {version}，请在继续受限操作前重新阅读并确认。')
            WHEN 'vi' THEN COALESCE(NULLIF(body.vi_value,''), 'Công bố rủi ro {jurisdiction} đã cập nhật lên {version}. Vui lòng đọc và xác nhận lại.')
            ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(body.translations_json,
                     CONCAT('$.',JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1)))))),''),NULLIF(body.en_value,''),'{jurisdiction} risk disclosure is now {version}. Please read and acknowledge it again.') END,'{jurisdiction}',#{jurisdiction}),'{version}',#{version}),512),
                   CASE LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))
            WHEN 'zh' THEN COALESCE(NULLIF(cta.zh_value,''), '立即确认')
            WHEN 'vi' THEN COALESCE(NULLIF(cta.vi_value,''), 'Xác nhận ngay')
            ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cta.translations_json,
                     CONCAT('$.',JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1)))))),''),NULLIF(cta.en_value,''),'Review now') END,
                   '/pages/me/risk-disclosure',
                   0, 'QUEUED', 0, #{now}, #{now}, #{now}, 0
               FROM nx_user u
              LEFT JOIN nx_i18n_message_version title ON title.message_key='notifications.disclosure.title' AND title.status='PUBLISHED' AND title.is_deleted=0
              LEFT JOIN nx_i18n_message_version body ON body.message_key='notifications.disclosure.body' AND body.status='PUBLISHED' AND body.is_deleted=0
              LEFT JOIN nx_i18n_message_version cta ON cta.message_key='notifications.disclosure.cta' AND cta.status='PUBLISHED' AND cta.is_deleted=0
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = u.id AND pref.is_deleted = 0
             WHERE u.is_deleted = 0 AND u.status = 'ACTIVE'
               AND UPPER(TRIM(u.country_code)) IN
               <foreach item="country" collection="countryAliases" open="(" separator="," close=")">
                 UPPER(#{country})
               </foreach>
            ON DUPLICATE KEY UPDATE biz_no = VALUES(biz_no)
            </script>
            """)
    int insertDisclosureReackNotifications(
            @Param("bizNo") String bizNo,
            @Param("jurisdiction") String jurisdiction,
            @Param("version") String version,
            @Param("countryAliases") List<String> countryAliases,
            @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_notification (
                biz_no, user_id, type, priority, title, body, cta_label, cta_href,
                read_flag, push_status, push_attempts, next_push_at, created_at, updated_at, is_deleted)
            SELECT #{bizNo}, u.id, UPPER(#{kind}), LOWER(#{priority}),
                   LEFT(CASE
                       WHEN LOWER(u.language) LIKE 'vi%' THEN #{titleVi}
                       WHEN LOWER(u.language) LIKE 'zh%' AND locale_policy.chinese_enabled THEN #{titleZh}
                       ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, CONCAT('$.', JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))), '.title'))),''), #{titleEn})
                   END, 128),
                   LEFT(CASE
                       WHEN LOWER(u.language) LIKE 'vi%' THEN #{bodyVi}
                       WHEN LOWER(u.language) LIKE 'zh%' AND locale_policy.chinese_enabled THEN #{bodyZh}
                       ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, CONCAT('$.', JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))), '.body'))),''), #{bodyEn})
                   END, 512),
                   CASE WHEN LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1)) IN ('id','ms','fil','ru','kk','uz') AND #{ctaHref} <> ''
                        THEN COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, CONCAT('$.', JSON_QUOTE(LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1))), '.ctaLabel'))),''), NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, '$.en.ctaLabel')),''), 'View details')
                        WHEN LOWER(u.language) LIKE 'zh%' AND locale_policy.chinese_enabled THEN #{ctaLabel}
                        WHEN LOWER(u.language) LIKE 'vi%'
                        THEN COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, '$.vi.ctaLabel')),''), NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, '$.en.ctaLabel')),''), #{ctaLabel})
                        ELSE COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(#{translations}, '$.en.ctaLabel')),''), #{ctaLabel})
                   END, #{ctaHref},
                   0, 'QUEUED', 0, #{now}, #{now}, #{now}, 0
               FROM nx_user u
              CROSS JOIN (
                  SELECT
            """ + CHINESE_INTERFACE_ENABLED + """
                  AS chinese_enabled
              ) locale_policy
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = u.id AND pref.is_deleted = 0
             WHERE u.is_deleted = 0
               AND u.status = 'ACTIVE'
               AND (
                   LOWER(#{priority}) = 'critical'
                   OR COALESCE(CASE LOWER(#{kind})
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
               AND (#{language} = 'all' OR LOWER(SUBSTRING_INDEX(REPLACE(TRIM(u.language),'_','-'),'-',1)) = #{language})
               AND TIMESTAMPDIFF(DAY, u.created_at, #{now}) > #{registrationDaysMin}
            ON DUPLICATE KEY UPDATE
                biz_no = VALUES(biz_no)
            """)
    int insertLocalizedCampaignNotifications(
            @Param("bizNo") String bizNo,
            @Param("kind") String kind,
            @Param("priority") String priority,
            @Param("language") String language,
            @Param("registrationDaysMin") int registrationDaysMin,
            @Param("titleZh") String titleZh,
            @Param("bodyZh") String bodyZh,
            @Param("titleVi") String titleVi,
            @Param("bodyVi") String bodyVi,
            @Param("titleEn") String titleEn,
            @Param("bodyEn") String bodyEn,
            @Param("translations") String translations,
            @Param("ctaLabel") String ctaLabel,
            @Param("ctaHref") String ctaHref,
            @Param("now") LocalDateTime now);

    default int insertCampaignNotifications(String bizNo, String kind, String priority, String language,
            int registrationDaysMin, String titleZh, String bodyZh, String titleVi, String bodyVi,
            String titleEn, String bodyEn, String ctaLabel, String ctaHref, LocalDateTime now) {
        return insertLocalizedCampaignNotifications(bizNo, kind, priority, language, registrationDaysMin,
                titleZh, bodyZh, titleVi, bodyVi, titleEn, bodyEn, null, ctaLabel, ctaHref, now);
    }

    @Update("""
            UPDATE nx_notification n
            LEFT JOIN nx_user_preference pref
              ON pref.user_id = n.user_id AND pref.is_deleted = 0
               SET n.push_status = 'DELIVERED', n.pushed_at = #{now}, n.next_push_at = NULL, n.updated_at = #{now}
             WHERE n.biz_no = #{bizNo}
               AND n.is_deleted = 0
               AND n.push_status = 'QUEUED'
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
            """)
    int markCampaignNotificationsDelivered(@Param("bizNo") String bizNo, @Param("now") LocalDateTime now);

    @Select("""
            SELECT COUNT(*)
              FROM nx_notification n
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.biz_no = #{bizNo}
               AND n.is_deleted = 0
               AND n.push_status IN ('DELIVERED','READ','SENT','SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
            """)
    int countNotificationsByBizNo(@Param("bizNo") String bizNo);

    @Select("""
            SELECT n.id notificationId, n.user_id userId, LOWER(n.type) kind,
                   LOWER(n.priority) priority, COALESCE(n.cta_href, '') ctaHref,
                   (n.read_flag = 1) alreadyRead, #{currentPhase} phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, #{now}), 0) accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') cohort
              FROM nx_notification n
              JOIN nx_user u ON u.id=n.user_id AND u.is_deleted=0
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.biz_no=#{bizNo} AND n.is_deleted=0
               AND n.push_status IN ('DELIVERED','READ','SENT','SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
             ORDER BY n.id
            """)
    List<NotificationEventFact> selectNotificationEventFactsByBizNo(
            @Param("bizNo") String bizNo,
            @Param("currentPhase") String currentPhase,
            @Param("now") LocalDateTime now);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user
             WHERE is_deleted = 0
               AND status = 'ACTIVE'
               AND (#{language} = 'all' OR LOWER(SUBSTRING_INDEX(REPLACE(TRIM(language),'_','-'),'-',1)) = #{language})
               AND TIMESTAMPDIFF(DAY, created_at, #{now}) > #{registrationDaysMin}
            """)
    long countAudience(
            @Param("language") String language,
            @Param("registrationDaysMin") int registrationDaysMin,
            @Param("now") LocalDateTime now);

    @Select("""
            SELECT campaign_no
              FROM nx_notification_campaign
             WHERE is_deleted = 0
               AND status = 'SCHEDULED'
               AND STR_TO_DATE(REPLACE(schedule_text, 'T', ' '), '%Y-%m-%d %H:%i:%s') <= #{now}
             ORDER BY schedule_text ASC, id ASC
             LIMIT #{limit}
            """)
    List<String> selectDueScheduledCampaignNos(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("""
            UPDATE nx_notification_campaign
               SET name = #{name}, kind = #{kind}, tier = #{tier}, audience = #{audience},
                   reach_label = #{reachLabel}, body_en = #{bodyEn}, body_zh = #{bodyZh}, body_vi = #{bodyVi},
                   translations_json = COALESCE(#{translations}, translations_json),
                   cta_label = #{ctaLabel}, cta_href = #{ctaHref}, budget_usd = #{budgetUsd},
                   last_operator = #{operator}, revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status = 'DRAFT'
               AND revision = #{expectedRevision}
            """)
    int updateDraftIfRevision(
            @Param("campaignNo") String campaignNo,
            @Param("name") String name,
            @Param("kind") String kind,
            @Param("tier") String tier,
            @Param("audience") String audience,
            @Param("reachLabel") String reachLabel,
            @Param("bodyEn") String bodyEn,
            @Param("bodyZh") String bodyZh,
            @Param("bodyVi") String bodyVi,
            @Param("translations") String translations,
            @Param("ctaLabel") String ctaLabel,
            @Param("ctaHref") String ctaHref,
            @Param("budgetUsd") java.math.BigDecimal budgetUsd,
            @Param("operator") String operator,
            @Param("expectedRevision") long expectedRevision,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET status = 'SCHEDULED', schedule_text = #{schedule}, last_operator = #{operator},
                   revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status = 'DRAFT'
               AND revision = #{expectedRevision}
            """)
    int scheduleDraftIfRevision(
            @Param("campaignNo") String campaignNo,
            @Param("schedule") String schedule,
            @Param("operator") String operator,
            @Param("expectedRevision") long expectedRevision,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET status = 'SENDING', revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status = 'SCHEDULED'
            """)
    int claimScheduled(@Param("campaignNo") String campaignNo, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET status = 'SENDING', revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status IN ('DRAFT', 'SCHEDULED')
               AND revision = #{expectedRevision}
            """)
    int claimForImmediateDispatch(
            @Param("campaignNo") String campaignNo,
            @Param("expectedRevision") long expectedRevision,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET status = 'CANCELLED', schedule_text = '已取消', last_operator = #{operator},
                   revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status = 'SCHEDULED'
               AND revision = #{expectedRevision}
            """)
    int cancelScheduled(
            @Param("campaignNo") String campaignNo,
            @Param("operator") String operator,
            @Param("expectedRevision") long expectedRevision,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET is_deleted = 1, revision = revision + 1, updated_at = #{now}
             WHERE campaign_no = #{campaignNo}
               AND is_deleted = 0
               AND status IN ('DRAFT', 'CANCELLED')
               AND revision = #{expectedRevision}
            """)
    int softDeleteDraft(
            @Param("campaignNo") String campaignNo,
            @Param("expectedRevision") long expectedRevision,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_notification_campaign
               SET status = CASE
                       WHEN schedule_text REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?$'
                       THEN 'SCHEDULED' ELSE 'DRAFT' END,
                   updated_at = #{now},
                   revision = revision + 1,
                   last_operator = 'system-recovery'
             WHERE is_deleted = 0
               AND status = 'SENDING'
               AND updated_at < #{staleBefore}
            """)
    int recoverStaleSending(@Param("staleBefore") LocalDateTime staleBefore, @Param("now") LocalDateTime now);

    // Display groups follow App src/lib/notification-category.ts, independently of preference buckets.
    @Select("""
            <script>
            SELECT n.id,
                   LOWER(n.type) AS kind,
                   LOWER(n.priority) AS priority,
                   n.title,
                   n.body,
                   COALESCE(n.cta_label, '') AS ctaLabel,
                   COALESCE(n.cta_href, '') AS ctaHref,
                   n.created_at AS createdAt,
                   CASE WHEN n.read_flag = 1 THEN COALESCE(n.read_at, n.updated_at) ELSE NULL END AS readAt,
                   CASE WHEN LOWER(n.type)='earning_credited'
                        THEN NULLIF(SUBSTRING_INDEX(n.cta_href,'receiptNo=',-1),'') END AS earningReceiptNo,
                   CASE WHEN LOWER(n.type)='earning_credited' THEN (
                        SELECT SUM(e.amount) FROM nx_earning_event e
                         WHERE e.receipt_no=SUBSTRING_INDEX(n.cta_href,'receiptNo=',-1) AND e.user_id=n.user_id
                           AND e.asset='USDT' AND e.status='POSTED' AND e.is_deleted=0 AND e.amount>0) END AS earningUsdt,
                   CASE WHEN LOWER(n.type)='earning_credited' THEN (
                        SELECT SUM(e.amount) FROM nx_earning_event e
                         WHERE e.receipt_no=SUBSTRING_INDEX(n.cta_href,'receiptNo=',-1) AND e.user_id=n.user_id
                           AND e.asset='UVT' AND e.status='POSTED' AND e.is_deleted=0 AND e.amount>0) END AS earningUvt,
                   CASE WHEN LOWER(n.type)='earning_credited' THEN (
                        SELECT d.name FROM nx_earning_event e JOIN nx_user_device d ON d.id=e.user_device_id
                         WHERE e.receipt_no=SUBSTRING_INDEX(n.cta_href,'receiptNo=',-1) AND e.user_id=n.user_id
                           AND e.is_deleted=0 ORDER BY e.id LIMIT 1) END AS earningDeviceName,
                   CASE WHEN LOWER(n.type)='earning_credited' THEN (
            """ + AppTaskAssignmentMapper.EARNING_TASK_CLASS_BY_RECEIPT + """
                        AND r.user_id=n.user_id AND r.receipt_no=SUBSTRING_INDEX(n.cta_href,'receiptNo=',-1)
                   ) END AS earningTaskClass,
                   CASE WHEN n.type='system' AND n.biz_no LIKE 'B303-%' THEN n.biz_no END AS noticeNo
              FROM nx_notification n
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.user_id = #{userId}
               AND n.is_deleted = 0
               AND n.push_status IN ('DELIVERED', 'READ', 'SENT', 'SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
               <if test='cursorId != null'>AND n.id &lt; #{cursorId}</if>
               <if test='priority != null and priority != ""'>AND LOWER(n.priority) = #{priority}</if>
               <if test='category != null and category != "all"'>
                 <bind name="kindTrimPattern" value="@ffdd.opsconsole.content.mapper.NotificationCampaignMapper@APP_TEXT_TRIM_REGEX" />
                 AND CASE
                     WHEN CAST(LOWER(REGEXP_REPLACE(n.type, #{kindTrimPattern}, '')) AS BINARY) IN ('wallet','payment_method','withdrawal','order','earning_credited',
                         'commission','staking','nova_commission','funds_result') THEN 'finance'
                     WHEN CAST(LOWER(REGEXP_REPLACE(n.type, #{kindTrimPattern}, '')) AS BINARY) IN ('device','dailysummary','nova_dailysummary',
                         'nova_upgrade','nova_tradein','device_expiry','device_alert') THEN 'device'
                     WHEN CAST(LOWER(REGEXP_REPLACE(n.type, #{kindTrimPattern}, '')) AS BINARY) IN ('team','nova_team','nova_team_event') THEN 'team'
                     WHEN CAST(LOWER(REGEXP_REPLACE(n.type, #{kindTrimPattern}, '')) AS BINARY) IN ('marketing','market','nova_market','nova_staking',
                         'nova_staking_event','nova_market_event','genesis','nova_genesis','reward',
                         'nova_eventclaim','nova_quest','nova_tasklockmonthly') THEN 'rewards'
                     ELSE 'system'
                 END = #{category}
               </if>
             ORDER BY n.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<NotificationPageRow> selectUserNotifications(
            @Param("userId") Long userId,
            @Param("cursorId") Long cursorId,
            @Param("priority") String priority,
            @Param("limit") int limit,
            @Param("category") String category);

    @Select("""
            SELECT CASE
                   WHEN LOWER(SUBSTRING_INDEX(REPLACE(TRIM(language), '_', '-'), '-', 1)) = 'zh' AND NOT
            """ + CHINESE_INTERFACE_ENABLED + """
                   THEN 'en' ELSE REPLACE(TRIM(language), '_', '-') END
              FROM nx_user
             WHERE id = #{userId} AND is_deleted = 0
            """)
    String notificationReaderLanguage(@Param("userId") Long userId);

    record NotificationPageRow(Long id,String kind,String priority,String title,String body,String ctaLabel,String ctaHref,
                               LocalDateTime createdAt,LocalDateTime readAt,String earningReceiptNo,BigDecimal earningUsdt,
                               BigDecimal earningUvt,String earningDeviceName,String earningTaskClass,String noticeNo) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public NotificationPageRow {}

        public NotificationPageRow(Long id,String kind,String priority,String title,String body,String ctaLabel,
                                   String ctaHref,LocalDateTime createdAt,LocalDateTime readAt,String earningReceiptNo,
                                   BigDecimal earningUsdt,BigDecimal earningUvt,String earningDeviceName,String earningTaskClass) {
            this(id,kind,priority,title,body,ctaLabel,ctaHref,createdAt,readAt,earningReceiptNo,
                    earningUsdt,earningUvt,earningDeviceName,earningTaskClass,null);
        }

        public AppNotificationView view() {
            Map<String,Object> earning=earningReceiptNo==null?null:earningMap();
            return new AppNotificationView(id,kind,priority,title,body,ctaLabel,ctaHref,createdAt,readAt,earning,noticeNo);
        }
        private Map<String,Object> earningMap() {
            Map<String,Object> out=new java.util.LinkedHashMap<>();
            out.put("receiptNo",earningReceiptNo);
            out.put("usdt",money(earningUsdt));
            out.put("uvt",money(earningUvt));
            out.put("deviceName",earningDeviceName);
            out.put("taskClass",AppTaskAssignmentService.canonicalTaskClassOrNull(earningTaskClass));
            return out;
        }
        private static String money(BigDecimal value) {
            if(value==null) return null;
            String text=value.stripTrailingZeros().toPlainString();
            return text;
        }
    }

    default List<NotificationPageRow> selectUserNotifications(Long userId, Long cursorId, String priority, int limit) {
        return selectUserNotifications(userId, cursorId, priority, limit, null);
    }

    @Select("""
            SELECT COUNT(*) AS unread,
                   COUNT(*) - COUNT(CASE WHEN CAST(LOWER(n.type) AS BINARY) = 'earning_credited' THEN 1 END) AS actionableUnread
              FROM nx_notification n
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.user_id = #{userId}
               AND n.is_deleted = 0
               AND n.read_flag = 0
               AND n.push_status IN ('DELIVERED', 'READ', 'SENT', 'SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
            """)
    NotificationUnreadCounts countUnreadForUser(@Param("userId") Long userId);

    record NotificationUnreadCounts(long unread, long actionableUnread) {
    }

    @Update("""
            UPDATE nx_notification
               SET read_flag = 1, read_at = COALESCE(read_at, NOW()), push_status = 'READ', updated_at = NOW()
             WHERE id = #{notificationId} AND user_id = #{userId} AND is_deleted = 0 AND read_flag = 0
            """)
    int markUserNotificationRead(@Param("userId") Long userId, @Param("notificationId") Long notificationId);

    @Select("""
            SELECT n.id notificationId, n.user_id userId, LOWER(n.type) kind,
                   LOWER(n.priority) priority, COALESCE(n.cta_href, '') ctaHref,
                   (n.read_flag = 1) alreadyRead,
                   COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') cohort
              FROM nx_notification n
              JOIN nx_user u ON u.id=n.user_id AND u.is_deleted=0
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.id=#{notificationId} AND n.user_id=#{userId} AND n.is_deleted=0
               AND n.push_status IN ('DELIVERED','READ','SENT','SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
              LIMIT 1 FOR UPDATE
            """)
    NotificationEventFact lockNotificationEventFact(
            @Param("userId") Long userId, @Param("notificationId") Long notificationId);

    @Select("""
            SELECT n.id notificationId, n.user_id userId, LOWER(n.type) kind,
                   LOWER(n.priority) priority, COALESCE(n.cta_href, '') ctaHref,
                   FALSE alreadyRead,
                   COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') cohort
              FROM nx_notification n
              JOIN nx_user u ON u.id=n.user_id AND u.is_deleted=0
              LEFT JOIN nx_user_preference pref
                ON pref.user_id = n.user_id AND pref.is_deleted = 0
             WHERE n.user_id=#{userId} AND n.is_deleted=0 AND n.read_flag=0
               AND n.push_status IN ('DELIVERED','SENT','SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
             ORDER BY n.id FOR UPDATE
            """)
    List<NotificationEventFact> lockUnreadNotificationEventFacts(@Param("userId") Long userId);

    @Select("""
            SELECT user_id userId, notification_id notificationId, action, route,
                   idempotency_key idempotencyKey
             FROM nx_notification_action_receipt
             WHERE idempotency_key=#{idempotencyKey} AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    NotificationActionReceipt findNotificationActionReceipt(@Param("idempotencyKey") String idempotencyKey);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_withdrawal_order
                 WHERE withdrawal_no = #{withdrawalNo} AND user_id = #{userId}
                   AND chain = 'BANK-VND' AND is_deleted = 0
            )
            """)
    boolean ownsBankWithdrawal(@Param("userId") Long userId, @Param("withdrawalNo") String withdrawalNo);

    @Insert("""
            INSERT INTO nx_notification_action_receipt
              (notification_id,user_id,action,route,idempotency_key,created_at,is_deleted)
            VALUES
              (#{notificationId},#{userId},#{action},#{route},#{idempotencyKey},NOW(),0)
            """)
    int insertNotificationActionReceipt(
            @Param("userId") Long userId,
            @Param("notificationId") Long notificationId,
            @Param("action") String action,
            @Param("route") String route,
            @Param("idempotencyKey") String idempotencyKey);

    @Update("""
            <script>
            UPDATE nx_notification n
            LEFT JOIN nx_user_preference pref
              ON pref.user_id = n.user_id AND pref.is_deleted = 0
               SET n.read_flag = 1, n.read_at = COALESCE(n.read_at, NOW()),
                   n.push_status = 'READ', n.updated_at = NOW()
             WHERE n.user_id = #{userId} AND n.is_deleted = 0 AND n.read_flag = 0
               AND n.push_status IN ('DELIVERED', 'SENT', 'SUCCESS')
               AND (
                   LOWER(COALESCE(n.priority, '')) = 'critical'
                   OR COALESCE(CASE LOWER(n.type)
                       WHEN 'commission' THEN pref.notify_commission
                       WHEN 'team' THEN pref.notify_team
                       WHEN 'staking' THEN pref.notify_staking
                       WHEN 'market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'nova_market_event' THEN COALESCE(pref.notify_market, 0)
                       WHEN 'genesis' THEN pref.notify_genesis
                       ELSE pref.notify_system END, 1) = 1
               )
               AND n.id IN
               <foreach item="id" collection="notificationIds" open="(" separator="," close=")">
                 #{id}
               </foreach>
            </script>
            """)
    int markAllUserNotificationsRead(
            @Param("userId") Long userId,
            @Param("notificationIds") List<Long> notificationIds);

    @Update("""
            <script>
            <bind name="priorityTrimPattern" value="@ffdd.opsconsole.content.mapper.NotificationCampaignMapper@APP_TEXT_TRIM_REGEX" />
            UPDATE nx_notification
               SET is_deleted = 1, updated_at = NOW()
             WHERE user_id = #{userId} AND is_deleted = 0 AND read_flag = 1
               AND CAST(LOWER(REGEXP_REPLACE(COALESCE(priority, ''), #{priorityTrimPattern}, '')) AS BINARY) &lt;&gt; 'critical'
               AND CAST(LOWER(REGEXP_REPLACE(type, #{priorityTrimPattern}, '')) AS BINARY)
                   NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
            </script>
            """)
    int clearReadUserNotifications(@Param("userId") Long userId);

    @Select("""
            SELECT n.id notificationId, n.user_id userId, LOWER(n.type) kind,
                   COALESCE(LOWER(n.priority), '') priority, (n.is_deleted = 1) deleted,
                   COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') cohort
              FROM nx_notification n
              JOIN nx_user u ON u.id=n.user_id AND u.is_deleted=0
             WHERE n.id=#{notificationId} AND n.user_id=#{userId}
             FOR UPDATE
            """)
    NotificationCampaignRepository.DeletionFact lockNotificationForDeletion(
            @Param("userId") Long userId, @Param("notificationId") Long notificationId);

    @Update("""
            UPDATE nx_notification SET is_deleted=1, updated_at=NOW()
             WHERE id=#{notificationId} AND user_id=#{userId} AND is_deleted=0
            """)
    int deleteUserNotification(@Param("userId") Long userId, @Param("notificationId") Long notificationId);

    record RetentionCandidate(long id, long userId, String priority, LocalDateTime createdAt) {}

    @Select("""
            SELECT id, user_id AS userId, priority, created_at AS createdAt
              FROM (
                SELECT id, user_id, priority, created_at,
                       ROW_NUMBER() OVER (ORDER BY created_at DESC, id DESC) AS rn
                  FROM nx_notification
                 WHERE user_id = #{userId} AND is_deleted = 0 AND LOWER(priority) = #{priority}
                   AND LOWER(type) <> 'earning_credited'
                   AND LOWER(type) NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
              ) ranked
             WHERE rn > #{cap}
             ORDER BY id
            """)
    List<RetentionCandidate> selectOverCap(
            @Param("priority") String priority,
            @Param("cap") int cap,
            @Param("userId") Long userId);

    @Select("""
            SELECT id, user_id AS userId, priority, created_at AS createdAt
              FROM nx_notification
             WHERE user_id = #{userId} AND is_deleted = 0
               AND LOWER(priority) = 'low'
               AND LOWER(type) NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
               AND created_at < #{cutoff}
             ORDER BY id
            """)
    List<RetentionCandidate> selectExpiredLow(@Param("cutoff") LocalDateTime cutoff, @Param("userId") Long userId);

    @Update("""
            UPDATE nx_notification
               SET is_deleted = 1, updated_at = NOW()
             WHERE id = #{id} AND user_id = #{userId} AND is_deleted = 0
               AND priority = #{priority} AND created_at = #{createdAt}
            """)
    int retireNotification(RetentionCandidate candidate);

    // Global writers prune against the current rows inside the dispatch or cap-change transaction.
    @Update("""
            UPDATE nx_notification n
            JOIN (
                SELECT id FROM (
                    SELECT id,
                           ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY created_at DESC, id DESC) AS rn
                      FROM nx_notification
                     WHERE is_deleted = 0 AND LOWER(priority) = #{priority}
                       AND LOWER(type) <> 'earning_credited'
                       AND LOWER(type) NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
                ) ranked WHERE ranked.rn > #{cap}
            ) overflowed ON overflowed.id = n.id
               SET n.is_deleted = 1, n.updated_at = NOW()
            """)
    int pruneAllOverCap(@Param("priority") String priority, @Param("cap") int cap);

    @Update("""
            UPDATE nx_notification
               SET is_deleted = 1, updated_at = NOW()
             WHERE is_deleted = 0 AND LOWER(priority) = 'low'
               AND LOWER(type) NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
               AND created_at < #{cutoff}
            """)
    int expireAllLow(@Param("cutoff") LocalDateTime cutoff);

    @Select("""
            <script>
            SELECT id, user_id AS userId, priority, created_at AS createdAt
              FROM (
                SELECT id, user_id, priority, created_at,
                       ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY created_at DESC, id DESC) AS rn
                  FROM nx_notification
                 WHERE is_deleted = 0 AND LOWER(type) = 'earning_credited'
                 <if test="userId != null">AND user_id = #{userId}</if>
              ) ranked
             WHERE rn > #{cap}
             ORDER BY id
            </script>
            """)
    List<RetentionCandidate> selectOverEarningCap(@Param("cap") int cap, @Param("userId") Long userId);

    @Update("""
            UPDATE nx_notification n
            JOIN (
                SELECT id FROM (
                    SELECT id,
                           ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY created_at DESC, id DESC) AS rn
                      FROM nx_notification
                     WHERE is_deleted = 0 AND LOWER(type) = 'earning_credited'
                ) ranked WHERE ranked.rn > #{cap}
            ) overflowed ON overflowed.id = n.id
               SET n.is_deleted = 1, n.updated_at = NOW()
            """)
    int pruneAllEarningOverCap(@Param("cap") int cap);

    default int pruneNotificationsOverCap(String priority, int cap, Long userId) {
        if (userId == null) return pruneAllOverCap(priority, cap);
        return selectOverCap(priority, cap, userId).stream().mapToInt(this::retireNotification).sum();
    }

    default int pruneEarningOverCap(int cap, Long userId) {
        if (userId == null) return pruneAllEarningOverCap(cap);
        return selectOverEarningCap(cap, userId).stream().mapToInt(this::retireNotification).sum();
    }

    default int expireLowPriorityNotifications(LocalDateTime cutoff, Long userId) {
        if (userId == null) return expireAllLow(cutoff);
        return selectExpiredLow(cutoff, userId).stream().mapToInt(this::retireNotification).sum();
    }
}
