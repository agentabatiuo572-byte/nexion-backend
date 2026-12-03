package ffdd.opsconsole.growth.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Server-authoritative H3/H4/H5 user actions. */
@Mapper
// Statement-only command boundary spanning engagement, wallet and reward tables.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface AppGrowthEngagementMapper {

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "AND COALESCE(sandbox,0)=0 FOR UPDATE")
    Long lockActiveUser(@Param("userId") Long userId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "AND COALESCE(sandbox,0)=1 FOR UPDATE")
    Long lockActiveSandboxUser(@Param("userId") Long userId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "LIMIT 1")
    Long findActiveUser(@Param("userId") Long userId);

    @Select("""
            SELECT COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH,u.created_at,NOW()),0) accountAgeMonths,
                   DATE_FORMAT(u.created_at,'%x-W%v') cohort
              FROM nx_user u WHERE u.id=#{userId} AND u.is_deleted=0 LIMIT 1
            """)
    Attribution attribution(@Param("userId") Long userId);

    @Select("""
            SELECT voucher_id voucherId,audience
              FROM nx_growth_voucher
             WHERE voucher_id=#{voucherId} AND is_deleted=0 AND LOWER(status)='active'
               AND wheel_only=0
               AND (start_at=0 OR start_at<=#{nowMillis}) AND (end_at=0 OR end_at>=#{nowMillis})
               AND (claim_surfaces IS NULL OR JSON_LENGTH(claim_surfaces)=0
                    OR JSON_CONTAINS(claim_surfaces,JSON_QUOTE(#{surface})))
             LIMIT 1 FOR UPDATE
            """)
    VoucherClaimDefinition lockUserClaimableVoucher(
            @Param("voucherId") String voucherId,
            @Param("surface") String surface,
            @Param("nowMillis") long nowMillis);

    /**
     * Day-One instances are created at registration. Reads deliberately never
     * recreate an absent instance from current mission definitions.
     */
    @Select("""
            SELECT id instanceId,instance_key instanceKey,snapshot_status snapshotStatus,
                   entered_at enteredAt,eligibility_hours eligibilityHours,full_reward_hours fullRewardHours,
                   eligible_until eligibleUntil,tri_reward triReward,
                   quest_bonus_multiplier questBonusMultiplier,rhythm_month rhythmMonth,
                   required_task_count requiredTaskCount
              FROM nx_growth_day_one_instance
             WHERE user_id=#{userId} AND is_deleted=0
             ORDER BY entered_at DESC,id DESC
             LIMIT 1
            """)
    DayOneSnapshot findLatestDayOneSnapshot(@Param("userId") Long userId);

    @Select("""
            SELECT item.quest_code questCode,item.name name,'DAY_ONE' layer,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(item.name_translations_json, CONCAT('$."',#{locale},'".name'))),'') requestedName,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(item.name_translations_json, '$.en.name')),'') englishName,
                   item.category category,item.action_route actionRoute,
                   item.reward_points rewardNex,i.instance_key instanceKey,
                   CONCAT(DATE_FORMAT(i.entered_at,'%Y-%m-%dT%H:%i:%s'),@@session.time_zone) eligibleFrom,
                   CONCAT(DATE_FORMAT(i.eligible_until,'%Y-%m-%dT%H:%i:%s'),@@session.time_zone) eligibleUntil,
                   CASE WHEN NOW()<i.eligible_until THEN 1 ELSE 0 END eligible,
                   CASE WHEN NOW()>=i.eligible_until
                             AND UPPER(COALESCE(um.mission_status,'PENDING'))<>'CLAIMED' THEN 'EXPIRED'
                        ELSE CASE UPPER(COALESCE(um.mission_status,'PENDING'))
                          WHEN 'COMPLETED' THEN 'COMPLETED'
                          WHEN 'CLAIMABLE' THEN 'CLAIMABLE'
                          WHEN 'CLAIMED' THEN 'CLAIMED'
                          ELSE 'PENDING'
                        END END status,
                   item.ordinal ordinal
              FROM nx_growth_day_one_instance i
              JOIN nx_growth_day_one_instance_item item
                ON item.instance_id=i.id AND item.is_deleted=0
              LEFT JOIN nx_user_mission um
                ON um.user_id=#{userId} AND um.mission_id=item.source_mission_id
               AND um.instance_key=i.instance_key AND um.is_deleted=0
             WHERE i.id=#{instanceId} AND i.user_id=#{userId}
               AND i.snapshot_status='SNAPSHOT' AND i.is_deleted=0
             ORDER BY item.ordinal,item.id
            """)
    List<Map<String, Object>> dayOneSnapshotState(
            @Param("userId") Long userId, @Param("instanceId") Long instanceId, @Param("locale") String locale);

    @Select("""
            SELECT id instanceId,instance_key instanceKey,snapshot_status snapshotStatus,
                   entered_at enteredAt,eligibility_hours eligibilityHours,full_reward_hours fullRewardHours,
                   eligible_until eligibleUntil,tri_reward triReward,
                   quest_bonus_multiplier questBonusMultiplier,rhythm_month rhythmMonth,
                   required_task_count requiredTaskCount
              FROM nx_growth_day_one_instance
             WHERE user_id=#{userId} AND instance_key=#{instanceKey} AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    DayOneSnapshot lockDayOneSnapshot(
            @Param("userId") Long userId, @Param("instanceKey") String instanceKey);

    @Select("""
            SELECT item.quest_code questCode,UPPER(COALESCE(um.mission_status,'PENDING')) missionStatus
              FROM nx_growth_day_one_instance i
              JOIN nx_growth_day_one_instance_item item
                ON item.instance_id=i.id AND item.is_deleted=0
              LEFT JOIN nx_user_mission um
                ON um.user_id=#{userId} AND um.mission_id=item.source_mission_id
               AND um.instance_key=i.instance_key AND um.is_deleted=0
             WHERE i.id=#{instanceId} AND i.user_id=#{userId} AND i.instance_key=#{instanceKey}
               AND i.snapshot_status='SNAPSHOT' AND i.is_deleted=0
             ORDER BY item.ordinal,item.id
             FOR UPDATE
            """)
    List<DayOneSnapshotQuestState> lockDayOneSnapshotGroup(
            @Param("userId") Long userId,
            @Param("instanceId") Long instanceId,
            @Param("instanceKey") String instanceKey);

    /** CAS only snapshot members; current nx_mission status/name/reward cannot change this instance. */
    @Update("""
            UPDATE nx_user_mission um
              JOIN nx_growth_day_one_instance_item item
                ON item.source_mission_id=um.mission_id AND item.instance_id=#{instanceId}
               AND item.is_deleted=0
              JOIN nx_growth_day_one_instance i
                ON i.id=item.instance_id AND i.user_id=#{userId} AND i.instance_key=#{instanceKey}
               AND i.snapshot_status='SNAPSHOT' AND i.is_deleted=0
               SET um.mission_status='CLAIMED',um.updated_at=NOW()
             WHERE um.user_id=#{userId} AND um.instance_key=#{instanceKey} AND um.is_deleted=0
               AND UPPER(um.mission_status) IN ('COMPLETED','CLAIMABLE')
            """)
    int claimDayOneSnapshotGroup(
            @Param("userId") Long userId,
            @Param("instanceId") Long instanceId,
            @Param("instanceKey") String instanceKey);

    @Select("""
            SELECT m.id missionId,m.mission_code questCode,m.mission_type layer,m.reward_points rewardNex,
                   um.instance_key instanceKey,
                   CASE WHEN m.mission_type='DAY_ONE' THEN (SELECT c.config_value FROM nx_config_item c
                     WHERE c.config_key='growth.quest.day_one.tri_reward' AND c.status=1 AND c.is_deleted=0 LIMIT 1) END triReward,
                   GREATEST(TIMESTAMPDIFF(HOUR,u.created_at,NOW()),0) accountAgeHours,
                   COALESCE((SELECT CASE WHEN c.config_value REGEXP '^[0-9]{1,3}$'
                                         AND CAST(c.config_value AS UNSIGNED) BETWEEN 24 AND 720
                                    THEN CAST(c.config_value AS UNSIGNED) END
                      FROM nx_config_item c WHERE c.config_key='growth.quest.day_one.eligibility_hours'
                       AND c.status=1 AND c.is_deleted=0 LIMIT 1),72) eligibilityHours
              FROM nx_user_mission um
              JOIN nx_mission m ON m.id=um.mission_id AND m.is_deleted=0
                AND (m.status=1 OR (m.status=0 AND m.mission_type IN ('WEEKLY_T1','WEEKLY_T2')
                     AND EXISTS (SELECT 1 FROM nx_growth_quest_completion_fact cf
                       JOIN nx_event_outbox o ON o.event_id=SUBSTRING_INDEX(cf.event_id,':',1)
                         AND o.is_server_authoritative=1 AND o.is_deleted=0
                         AND o.event_type=CASE m.mission_code
                           WHEN 'weekly_t2_browse_store' THEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED'
                           WHEN 'weekly_t2_invite_friend' THEN 'H3_REFERRAL_REGISTERED'
                           WHEN 'weekly_t2_nex_swap' THEN 'H3_EXCHANGE_COMPLETED'
                           WHEN 'weekly_t2_ai_jobs_50' THEN 'H3_COMPUTE_COMPLETED_50'
                           WHEN 'weekly_t2_genesis_browse' THEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' END
                       JOIN nx_growth_account_weekly_period proof_period
                         ON proof_period.user_id=cf.user_id AND proof_period.instance_key=cf.instance_key
                       JOIN nx_growth_weekly_definition proof_week ON proof_week.instance_key=proof_period.instance_key
                         AND proof_week.eligible_from<=o.event_ts AND proof_week.eligible_until>o.event_ts
                         AND o.event_ts<=NOW(6)
                       WHERE cf.user_id=um.user_id AND cf.mission_id=um.mission_id
                         AND cf.instance_key=um.instance_key AND cf.quest_code=m.mission_code
                         AND cf.event_id LIKE CONCAT(o.event_id,':%')
                         AND cf.producer='SYSTEM' AND cf.is_deleted=0)))
              JOIN nx_user u ON u.id=um.user_id AND u.status='ACTIVE' AND u.is_deleted=0
              LEFT JOIN nx_growth_account_weekly_period wp ON wp.user_id=um.user_id AND wp.instance_key=um.instance_key
              LEFT JOIN nx_growth_weekly_definition wh ON wh.instance_key=wp.instance_key
                AND wh.eligible_from<=NOW(6)
                AND wh.eligible_until>NOW(6)
             WHERE um.user_id=#{userId} AND m.mission_code=#{questCode}
               AND um.instance_key=#{instanceKey}
               AND um.instance_key=CASE
                     WHEN m.mission_type='DAY_ONE' THEN CONCAT('DAY_ONE:',DATE_FORMAT(u.created_at,'%Y%m%dT%H%i%s'))
                     ELSE wh.instance_key
                   END
               AND (m.mission_type<>'DAY_ONE' OR NOW()<DATE_ADD(u.created_at,INTERVAL COALESCE((
                     SELECT CASE WHEN c.config_value REGEXP '^[0-9]{1,3}$'
                                      AND CAST(c.config_value AS UNSIGNED) BETWEEN 24 AND 720
                                 THEN CAST(c.config_value AS UNSIGNED) END
                       FROM nx_config_item c
                      WHERE c.config_key='growth.quest.day_one.eligibility_hours'
                        AND c.status=1 AND c.is_deleted=0 LIMIT 1),72) HOUR))
               AND UPPER(um.mission_status) IN ('COMPLETED','CLAIMABLE') AND um.is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    QuestReward lockClaimableQuest(
            @Param("userId") Long userId, @Param("questCode") String questCode,
            @Param("instanceKey") String instanceKey);

    /**
     * Locked diagnostic state used only when a claim cannot proceed. It keeps the
     * public error precise without broadening either claim eligibility or rewards.
     */
    @Select("""
            SELECT UPPER(COALESCE(um.mission_status,'PENDING')) missionStatus,
                   m.status definitionStatus,
                   CASE
                     WHEN m.mission_type='DAY_ONE' AND NOW()>=DATE_ADD(u.created_at,INTERVAL COALESCE((
                       SELECT CASE WHEN c.config_value REGEXP '^[0-9]{1,3}$'
                                        AND CAST(c.config_value AS UNSIGNED) BETWEEN 24 AND 720
                                   THEN CAST(c.config_value AS UNSIGNED) END
                         FROM nx_config_item c
                        WHERE c.config_key='growth.quest.day_one.eligibility_hours'
                          AND c.status=1 AND c.is_deleted=0 LIMIT 1),72) HOUR) THEN 1
                     WHEN m.mission_type<>'DAY_ONE' AND wh.instance_key IS NULL THEN 1
                     ELSE 0
                   END expired
              FROM nx_user_mission um
              JOIN nx_mission m ON m.id=um.mission_id AND m.is_deleted=0
              JOIN nx_user u ON u.id=um.user_id AND u.status='ACTIVE' AND u.is_deleted=0
              LEFT JOIN nx_growth_account_weekly_period wp ON wp.user_id=um.user_id AND wp.instance_key=um.instance_key
              LEFT JOIN nx_growth_weekly_definition wh ON wh.instance_key=wp.instance_key
                AND wh.eligible_from<=NOW(6)
                AND wh.eligible_until>NOW(6)
             WHERE um.user_id=#{userId} AND m.mission_code=#{questCode}
               AND um.instance_key=#{instanceKey} AND um.is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    QuestClaimState lockQuestClaimState(
            @Param("userId") Long userId,
            @Param("questCode") String questCode,
            @Param("instanceKey") String instanceKey);

    @Select("""
            SELECT m.id missionId,UPPER(COALESCE(um.mission_status,'PENDING')) missionStatus
              FROM nx_mission m
              LEFT JOIN nx_user_mission um
                ON um.mission_id=m.id AND um.user_id=#{userId}
               AND um.instance_key=#{instanceKey} AND um.is_deleted=0
             WHERE m.mission_type='DAY_ONE' AND m.status=1 AND m.is_deleted=0
             ORDER BY m.id
             FOR UPDATE
            """)
    List<DayOneQuestState> lockDayOneGroup(
            @Param("userId") Long userId,
            @Param("instanceKey") String instanceKey);

    @Update("""
            UPDATE nx_user_mission um
              JOIN nx_mission m ON m.id=um.mission_id
               AND m.mission_type='DAY_ONE' AND m.status=1 AND m.is_deleted=0
               SET um.mission_status='CLAIMED',um.updated_at=NOW()
             WHERE um.user_id=#{userId} AND um.instance_key=#{instanceKey}
               AND UPPER(um.mission_status) IN ('COMPLETED','CLAIMABLE') AND um.is_deleted=0
            """)
    int claimDayOneGroup(
            @Param("userId") Long userId,
            @Param("instanceKey") String instanceKey);

    @Select("""
            SELECT q.mission_code questCode,
                   q.mission_name name,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.mission.\"', q.mission_code, '\".\"', #{locale}, '\".name'))),'') requestedName,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.mission.\"', q.mission_code, '\".\"', 'en', '\".name'))),'') englishName,
                   q.mission_type layer,
                   q.reward_points rewardNex,
                   q.tri_reward triReward,
                   q.account_age_hours accountAgeHours,
                   q.eligibility_hours eligibilityHours,
                   LOWER(q.mission_category) category,
                   q.action_route actionRoute,
                   q.instance_key instanceKey,
                   CONCAT(DATE_FORMAT(q.eligible_from,'%Y-%m-%dT%H:%i:%s'),@@session.time_zone) eligibleFrom,
                   CONCAT(DATE_FORMAT(q.eligible_until,'%Y-%m-%dT%H:%i:%s'),@@session.time_zone) eligibleUntil,
                   CASE WHEN q.definition_status<>1 AND q.paused_claim_verified=1
                                  AND q.eligible_from<=NOW(6)
                                  AND q.eligible_until>NOW(6)
                                  AND UPPER(COALESCE(um.mission_status,'PENDING')) IN ('COMPLETED','CLAIMABLE') THEN 1
                        WHEN q.definition_status<>1 THEN 0
                        WHEN q.mission_type='DAY_ONE' AND NOW()>=q.eligible_until THEN 0
                        WHEN q.mission_type<>'DAY_ONE' AND (q.instance_key IS NULL
                             OR q.eligible_from>NOW(6)
                             OR q.eligible_until<=NOW(6)) THEN 0 ELSE 1 END eligible,
                   CASE WHEN q.definition_status<>1 THEN CASE
                          WHEN UPPER(COALESCE(um.mission_status,'PENDING'))='CLAIMED' THEN 'CLAIMED'
                          WHEN q.paused_claim_verified=1
                               AND q.eligible_from<=NOW(6)
                               AND q.eligible_until>NOW(6)
                               AND UPPER(COALESCE(um.mission_status,'PENDING')) IN ('COMPLETED','CLAIMABLE') THEN 'CLAIMABLE'
                          ELSE 'EXPIRED' END
                        WHEN q.mission_type='DAY_ONE' AND NOW()>=q.eligible_until
                                  AND UPPER(COALESCE(um.mission_status, 'PENDING'))<>'CLAIMED' THEN 'EXPIRED'
                        WHEN q.mission_type<>'DAY_ONE' AND (q.instance_key IS NULL
                             OR q.eligible_from>NOW(6)
                             OR q.eligible_until<=NOW(6))
                             AND UPPER(COALESCE(um.mission_status,'PENDING'))<>'CLAIMED' THEN 'EXPIRED'
                        ELSE CASE UPPER(COALESCE(um.mission_status, 'PENDING'))
                          WHEN 'COMPLETED' THEN 'COMPLETED'
                          WHEN 'CLAIMABLE' THEN 'CLAIMABLE'
                          WHEN 'CLAIMED' THEN 'CLAIMED'
                          ELSE 'PENDING'
                        END
                   END status,
                   q.updated_at updatedAt
              FROM (
                    SELECT m.*,m.status definition_status,
                           CASE WHEN m.status<>1 AND historical.id IS NOT NULL
                                     AND m.mission_type IN ('WEEKLY_T1','WEEKLY_T2')
                                     AND EXISTS (SELECT 1 FROM nx_growth_quest_completion_fact cf
                                       JOIN nx_event_outbox o
                                         ON o.event_id=SUBSTRING_INDEX(cf.event_id,':',1)
                                        AND o.is_server_authoritative=1 AND o.is_deleted=0
                                        AND o.event_type=CASE m.mission_code
                                          WHEN 'weekly_t2_browse_store' THEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED'
                                          WHEN 'weekly_t2_invite_friend' THEN 'H3_REFERRAL_REGISTERED'
                                          WHEN 'weekly_t2_nex_swap' THEN 'H3_EXCHANGE_COMPLETED'
                                          WHEN 'weekly_t2_ai_jobs_50' THEN 'H3_COMPUTE_COMPLETED_50'
                                          WHEN 'weekly_t2_genesis_browse' THEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' END
                                       JOIN nx_growth_account_weekly_period proof_period
                                         ON proof_period.user_id=cf.user_id AND proof_period.instance_key=cf.instance_key
                                       JOIN nx_growth_weekly_definition proof_week ON proof_week.instance_key=proof_period.instance_key
                                         AND proof_week.eligible_from<=o.event_ts AND proof_week.eligible_until>o.event_ts
                                         AND o.event_ts<=NOW(6)
                                      WHERE cf.user_id=u.id AND cf.mission_id=m.id
                                        AND cf.instance_key=historical.instance_key AND cf.quest_code=m.mission_code
                                        AND cf.event_id LIKE CONCAT(o.event_id,':%')
                                        AND cf.producer='SYSTEM' AND cf.is_deleted=0)
                                THEN 1 ELSE 0 END paused_claim_verified,
                           CASE WHEN m.mission_type='DAY_ONE' THEN (SELECT c.config_value FROM nx_config_item c
                             WHERE c.config_key='growth.quest.day_one.tri_reward' AND c.status=1 AND c.is_deleted=0 LIMIT 1) END tri_reward,
                           GREATEST(TIMESTAMPDIFF(HOUR,u.created_at,NOW()),0) account_age_hours,
                           COALESCE((SELECT CASE WHEN c.config_value REGEXP '^[0-9]{1,3}$'
                                                 AND CAST(c.config_value AS UNSIGNED) BETWEEN 24 AND 720
                                            THEN CAST(c.config_value AS UNSIGNED) END
                              FROM nx_config_item c WHERE c.config_key='growth.quest.day_one.eligibility_hours'
                               AND c.status=1 AND c.is_deleted=0 LIMIT 1),72) eligibility_hours,
                           CASE
                             WHEN m.status<>1 THEN historical.instance_key
                             WHEN m.mission_type='DAY_ONE' THEN CONCAT('DAY_ONE:',DATE_FORMAT(u.created_at,'%Y%m%dT%H%i%s'))
                             ELSE current_week.instance_key
                           END instance_key,
                           CASE WHEN m.mission_type='DAY_ONE' THEN u.created_at
                                WHEN m.status<>1 THEN COALESCE(history_week.eligible_from,
                                    CASE WHEN historical.instance_key REGEXP '^WEEK:[0-9]{4}-W[0-9]{2}$'
                                      THEN STR_TO_DATE(CONCAT(SUBSTRING(historical.instance_key,6),'-1'),'%x-W%v-%w') END)
                                ELSE current_week.eligible_from
                           END eligible_from,
                           CASE WHEN m.mission_type='DAY_ONE' THEN DATE_ADD(u.created_at,INTERVAL COALESCE((
                                  SELECT CASE WHEN c.config_value REGEXP '^[0-9]{1,3}$'
                                                   AND CAST(c.config_value AS UNSIGNED) BETWEEN 24 AND 720
                                              THEN CAST(c.config_value AS UNSIGNED) END
                                    FROM nx_config_item c
                                   WHERE c.config_key='growth.quest.day_one.eligibility_hours'
                                     AND c.status=1 AND c.is_deleted=0 LIMIT 1),72) HOUR)
                                WHEN m.status<>1 THEN COALESCE(history_week.eligible_until,
                                    CASE WHEN historical.instance_key REGEXP '^WEEK:[0-9]{4}-W[0-9]{2}$'
                                      THEN DATE_ADD(STR_TO_DATE(CONCAT(SUBSTRING(historical.instance_key,6),'-1'),'%x-W%v-%w'),INTERVAL 7 DAY) END)
                                ELSE current_week.eligible_until
                           END eligible_until
                     FROM nx_mission m
                      JOIN nx_user u ON u.id=#{userId} AND u.status='ACTIVE' AND u.is_deleted=0
                      LEFT JOIN (nx_growth_account_weekly_period current_period
                        JOIN nx_growth_weekly_definition current_week ON current_week.instance_key=current_period.instance_key
                         AND current_week.eligible_from<=NOW(6)
                         AND current_week.eligible_until>NOW(6))
                        ON current_period.user_id=u.id
                      LEFT JOIN nx_user_mission historical
                        ON historical.id=(SELECT candidate.id FROM nx_user_mission candidate
                           WHERE candidate.user_id=#{userId} AND candidate.mission_id=m.id
                             AND candidate.is_deleted=0
                           ORDER BY (candidate.instance_key=current_week.instance_key) DESC,
                                    candidate.updated_at DESC,candidate.id DESC LIMIT 1)
                      LEFT JOIN nx_growth_weekly_definition history_week ON history_week.instance_key=historical.instance_key
                     WHERE m.is_deleted=0 AND (m.status=1 OR historical.id IS NOT NULL)
                       AND m.mission_type IN ('DAY_ONE','WEEKLY_T1','WEEKLY_T2')
                       AND (m.mission_type='DAY_ONE' OR m.status<>1 OR current_week.instance_key IS NOT NULL)
                       AND (m.status<>1 OR m.mission_code NOT IN
                            ('weekly_t2_browse_store','weekly_t2_invite_friend','weekly_t2_nex_swap',
                             'weekly_t2_ai_jobs_50','weekly_t2_genesis_browse')
                            OR EXISTS (SELECT 1 FROM nx_growth_quest_event_binding b
                                        WHERE b.quest_code=m.mission_code AND b.producer='SYSTEM'
                                          AND b.event_type=CASE m.mission_code
                                            WHEN 'weekly_t2_browse_store' THEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED'
                                            WHEN 'weekly_t2_invite_friend' THEN 'H3_REFERRAL_REGISTERED'
                                            WHEN 'weekly_t2_nex_swap' THEN 'H3_EXCHANGE_COMPLETED'
                                            WHEN 'weekly_t2_ai_jobs_50' THEN 'H3_COMPUTE_COMPLETED_50'
                                            WHEN 'weekly_t2_genesis_browse' THEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' END
                                          AND b.user_id_field='user_id' AND b.status=1 AND b.is_deleted=0))
                       -- BUG 139: 生效中但没有生效规范事件绑定的任务必须从 App 隐藏。
                       -- H3 的启用门(H3_MISSION_ACTIVE_BINDING_REQUIRED)只拦「新启用」,
                       -- 历史遗留的 active+unbound 行会照常下发,引导用户做真实动作却无法完成发奖。
                       -- 已进入过的实例(historical 命中)仍然保留,避免清掉用户既有进度。
                       AND (
                         m.status <> 1
                         OR EXISTS (
                           SELECT 1 FROM nx_growth_quest_event_binding b
                            WHERE b.quest_code = m.mission_code AND b.status = 1 AND b.is_deleted = 0
                         )
                       )
                   ) q
              LEFT JOIN nx_user_mission um
                ON um.mission_id=q.id AND um.user_id=#{userId}
               AND um.instance_key=q.instance_key AND um.is_deleted=0
             ORDER BY FIELD(q.mission_type,'DAY_ONE','WEEKLY_T1','WEEKLY_T2'),q.id
            """)
    List<Map<String, Object>> questState(@Param("userId") Long userId, @Param("locale") String locale);

    @Select("""
            <script>
            SELECT biz_no bizNo,amount
              FROM nx_wallet_ledger
             WHERE user_id=#{userId}
               AND biz_no IN
                 <foreach collection="bizNos" item="bizNo" open="(" separator="," close=")">#{bizNo}</foreach>
               AND BINARY biz_type='QUEST_REWARD' AND BINARY asset='UVT' AND BINARY direction='IN'
               AND BINARY status='POSTED' AND is_deleted=0 AND amount&gt;0
            </script>
            """)
    List<WeeklyQuestCredit> weeklyQuestCredits(@Param("userId") Long userId, @Param("bizNos") List<String> bizNos);

    String EVENT_STATE_SELECT = """
            SELECT q.quest_code eventCode,
                   LOWER(q.target_type) kind,
                   CASE
                     WHEN q.status=2 OR (q.ends_at IS NOT NULL AND q.ends_at<=UTC_TIMESTAMP()) THEN 'ended'
                     WHEN q.status=0 OR (q.starts_at IS NOT NULL AND q.starts_at>UTC_TIMESTAMP()) THEN 'upcoming'
                     ELSE 'ongoing'
                   END state,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', #{locale}, '\".name'))),''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', 'en', '\".name'))),''),q.quest_name) title,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', #{locale}, '\".description'))),''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', 'en', '\".description'))),''),COALESCE(q.description,'')) subtitle,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', #{locale}, '\".rewardName'))),''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT((SELECT CASE WHEN JSON_VALID(config_value) THEN config_value ELSE '{}' END FROM nx_config_item WHERE config_key='growth.content.localized' AND status=1 AND is_deleted=0 LIMIT 1), CONCAT('$.event.\"', q.quest_code, '\".\"', 'en', '\".rewardName'))),''),q.reward_name) rewardName,
                   UPPER(CASE WHEN LOWER(q.target_type)<>'wheel' AND u.id IS NOT NULL
                              THEN u.reward_type ELSE q.reward_type END) rewardType,
                   CASE WHEN LOWER(q.target_type)<>'wheel' AND u.id IS NOT NULL
                        THEN u.reward_amount ELSE q.reward_amount END rewardAmount,
                   CASE WHEN q.badge_achievement_code='FEATURED' THEN 1 ELSE 0 END featured,
                   CASE WHEN LOWER(q.target_type)<>'wheel' AND q.target_value>0 THEN 1 ELSE 0 END trackable,
                   CASE WHEN LOWER(q.target_type)='wheel' THEN 1 ELSE q.target_value END targetValue,
                   CASE WHEN LOWER(q.target_type)='wheel' THEN
                     CASE WHEN EXISTS (
                       SELECT 1 FROM nx_growth_wheel_spin s
                        WHERE s.user_id=#{userId} AND s.event_id=q.id
                          AND s.event_code=q.quest_code AND s.is_deleted=0
                     ) THEN 1 ELSE 0 END
                     ELSE COALESCE(u.progress_value,0)
                   END progressValue,
                   CASE
                     WHEN UPPER(COALESCE(u.claim_status,''))='CLAIMED' THEN 'CLAIMED'
                     WHEN u.id IS NOT NULL AND q.target_value>0 AND LOWER(q.target_type)<>'wheel' AND
                          (u.progress_value>=q.target_value
                           OR UPPER(COALESCE(u.claim_status,'')) IN ('COMPLETED','CLAIMABLE'))
                       THEN 'CLAIMABLE'
                     WHEN u.id IS NOT NULL OR (LOWER(q.target_type)='wheel' AND EXISTS (
                       SELECT 1 FROM nx_growth_wheel_spin s
                        WHERE s.user_id=#{userId} AND s.event_id=q.id
                          AND s.event_code=q.quest_code AND s.is_deleted=0
                     )) THEN 'JOINED'
                     ELSE 'AVAILABLE'
                   END userStatus,
                   q.geo_scope geo,
                   COALESCE(q.cta_href,'') href,
                   q.starts_at startsAt,
                   q.ends_at endsAt,
                   q.updated_at updatedAt
              FROM nx_event_quest q
              LEFT JOIN nx_user_event_quest u
                ON u.quest_id=q.id AND u.user_id=#{userId} AND u.is_deleted=0
            """;

    @Select(EVENT_STATE_SELECT + " WHERE q.target_type IN " + ffdd.opsconsole.growth.application.H4EventRuleService.ACTIVE_KINDS_SQL + " AND q.is_deleted=0 ORDER BY q.sort_order,q.id")
    List<Map<String, Object>> eventState(@Param("userId") Long userId, @Param("locale") String locale);

    // Detail-only lookup; the engine authorizes access from this user's historical rights.
    @Select(EVENT_STATE_SELECT + " WHERE q.target_type IN " + ffdd.opsconsole.growth.application.H4EventRuleService.ACTIVE_KINDS_SQL + " AND q.is_deleted=1 AND q.quest_code=#{eventCode}")
    List<Map<String,Object>> deletedEventState(@Param("userId") Long userId,@Param("locale") String locale,@Param("eventCode") String eventCode);

    @Select("""
            SELECT b.banner_code bannerCode,
                   b.base_reward baseReward,
                   b.multiplier,
                   b.countdown_days countdownDays,
                   b.countdown_hours countdownHours,
                   b.target_device targetDevice,
                   b.target_daily targetDaily,
                   (SELECT p.product_type FROM nx_product p
                     WHERE p.is_deleted=0 AND (p.product_no=b.target_device OR p.name=b.target_device)
                     ORDER BY p.id LIMIT 1) productType,
                   LOWER(b.status) status,
                   b.updated_at updatedAt
              FROM nx_growth_promo_banner b
             WHERE b.is_deleted=0
             ORDER BY b.sort_order,b.id
             LIMIT 1
            """)
    Map<String, Object> questPromoBanner();

    @Update("""
            UPDATE nx_user_mission SET mission_status='CLAIMED',updated_at=NOW()
             WHERE user_id=#{userId} AND mission_id=#{missionId} AND instance_key=#{instanceKey}
               AND UPPER(mission_status) IN ('COMPLETED','CLAIMABLE') AND is_deleted=0
               AND (instance_key LIKE 'DAY_ONE:%' OR EXISTS (
                 SELECT 1 FROM nx_growth_account_weekly_period wp
                 JOIN nx_growth_weekly_definition wh ON wh.instance_key=wp.instance_key
                  AND wh.eligible_from<=NOW(6)
                  AND wh.eligible_until>NOW(6)
                 WHERE wp.user_id=#{userId} AND wp.instance_key=#{instanceKey}))
            """)
    int claimQuest(
            @Param("userId") Long userId,
            @Param("missionId") Long missionId,
            @Param("instanceKey") String instanceKey);

    @Select("""
            SELECT id questId,quest_code eventCode,target_value targetValue,reward_type rewardType,
                   reward_amount rewardAmount,badge_achievement_code badgeCode
              FROM nx_event_quest
             WHERE quest_code=#{eventCode} AND status=1 AND is_deleted=0
               AND target_type IN ('discount','referral','wheel','regional','boost','seasonal','onboarding')
               AND (starts_at IS NULL OR starts_at<=UTC_TIMESTAMP()) AND (ends_at IS NULL OR ends_at>UTC_TIMESTAMP())
             LIMIT 1 FOR UPDATE
            """)
    EventReward lockOpenEvent(@Param("eventCode") String eventCode);

    @Insert("""
            INSERT IGNORE INTO nx_user_event_quest
              (user_id,quest_id,quest_code,progress_value,claim_status,reward_type,reward_amount,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{event.questId},#{event.eventCode},0,'JOINED',#{event.rewardType},#{event.rewardAmount},NOW(),NOW(),0)
            """)
    int joinEvent(@Param("userId") Long userId, @Param("event") EventReward event);

    String LEGACY_EVENT_OPEN = """
            q.status=1 AND q.is_deleted=0 AND q.target_value>0
            AND q.target_type IN ('discount','referral','regional','boost','seasonal','onboarding')
            AND (q.starts_at IS NULL OR q.starts_at<=UTC_TIMESTAMP())
            AND (q.ends_at IS NULL OR q.ends_at>UTC_TIMESTAMP())
            """;

    String LEGACY_EVENT_CLAIM_REMAINING = """
            AND u.progress_value>=q.target_value AND UPPER(u.claim_status)<>'CLAIMED'
            """;

    String LEGACY_EVENT_REWARD = """
            SELECT q.id questId,q.quest_code eventCode,q.target_value targetValue,
                   u.reward_type rewardType,u.reward_amount rewardAmount,q.badge_achievement_code badgeCode
              FROM nx_user_event_quest u
              JOIN nx_event_quest q ON q.id=u.quest_id AND q.quest_code=u.quest_code
             WHERE u.user_id=#{userId} AND u.quest_code=#{eventCode} AND u.is_deleted=0
               AND
            """ + LEGACY_EVENT_OPEN;

    @Select(LEGACY_EVENT_REWARD + LEGACY_EVENT_CLAIM_REMAINING + " LIMIT 1")
    EventReward findClaimableLegacyEvent(@Param("userId") Long userId, @Param("eventCode") String eventCode);

    @Select(LEGACY_EVENT_REWARD + """
               AND (u.progress_value>=q.target_value OR UPPER(u.claim_status) IN ('COMPLETED','CLAIMABLE'))
             LIMIT 1 FOR UPDATE
            """)
    EventReward lockClaimableEvent(@Param("userId") Long userId, @Param("eventCode") String eventCode);

    @Update("""
            UPDATE nx_user_event_quest u SET claim_status='CLAIMED',claimed_at=NOW(),updated_at=NOW()
             WHERE u.user_id=#{userId} AND u.quest_code=#{eventCode} AND u.is_deleted=0
               AND EXISTS (SELECT 1 FROM nx_event_quest q
                            WHERE q.id=u.quest_id AND q.quest_code=u.quest_code AND
            """ + LEGACY_EVENT_OPEN + LEGACY_EVENT_CLAIM_REMAINING + ")")
    int claimEvent(@Param("userId") Long userId, @Param("eventCode") String eventCode);

    String ACTIVE_ACHIEVEMENT = "achievement_code=#{badgeCode} AND status=1 AND is_deleted=0";
    String USER_ACHIEVEMENT_KEY = "user_id=#{userId} AND achievement_code=#{badgeCode}";

    // A soft-deleted holding occupies the same unique key and prevents a new insert.
    @Select("SELECT COALESCE((SELECT is_deleted=0 FROM nx_user_achievement WHERE " + USER_ACHIEVEMENT_KEY + "), "
            + "EXISTS(SELECT 1 FROM nx_achievement WHERE " + ACTIVE_ACHIEVEMENT + "))")
    boolean canGrantAchievement(@Param("userId") Long userId, @Param("badgeCode") String badgeCode);

    @Insert("""
            INSERT IGNORE INTO nx_user_achievement
              (user_id,achievement_id,achievement_code,achievement_status,unlocked_at,created_at,updated_at,is_deleted)
            SELECT #{userId},a.id,a.achievement_code,'UNLOCKED',NOW(),NOW(),NOW(),0
              FROM nx_achievement a
             WHERE
            """ + ACTIVE_ACHIEVEMENT)
    int unlockAchievement(@Param("userId") Long userId, @Param("badgeCode") String badgeCode);

    @Select("SELECT id FROM nx_user_achievement WHERE " + USER_ACHIEVEMENT_KEY + " AND is_deleted=0 LIMIT 1 FOR UPDATE")
    Long lockUserAchievement(@Param("userId") Long userId, @Param("badgeCode") String badgeCode);

    @Select("SELECT nex_available FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE")
    BigDecimal lockWalletNex(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_wallet SET nex_available=nex_available+#{amount},lifetime_earned=lifetime_earned+#{amount},
                   version=version+1,updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0
            """)
    int creditWalletNex(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @Insert("""
            INSERT INTO nx_wallet_ledger
              (user_id,biz_no,biz_type,asset,direction,amount,balance_after,status,remark,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{bizNo},#{bizType},'UVT','IN',#{amount},#{balanceAfter},'POSTED',#{remark},NOW(),NOW(),0)
            """)
    int insertNexLedger(
            @Param("userId") Long userId,
            @Param("bizNo") String bizNo,
            @Param("bizType") String bizType,
            @Param("amount") BigDecimal amount,
            @Param("balanceAfter") BigDecimal balanceAfter,
            @Param("remark") String remark);

    @Select("SELECT usdt_available FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE")
    BigDecimal lockWalletUsdt(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_wallet SET usdt_available=usdt_available+#{amount},
                   lifetime_earned=lifetime_earned+#{amount},version=version+1,updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0
            """)
    int creditWalletUsdt(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @Insert("""
            INSERT INTO nx_wallet_ledger
              (user_id,biz_no,biz_type,asset,direction,amount,balance_after,status,remark,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{bizNo},#{bizType},'USDT','IN',#{amount},#{balanceAfter},'POSTED',#{remark},NOW(),NOW(),0)
            """)
    int insertUsdtLedger(
            @Param("userId") Long userId,
            @Param("bizNo") String bizNo,
            @Param("bizType") String bizType,
            @Param("amount") BigDecimal amount,
            @Param("balanceAfter") BigDecimal balanceAfter,
            @Param("remark") String remark);

    @Select("SELECT COALESCE(SUM(points),0) FROM nx_points_ledger WHERE user_id=#{userId} AND is_deleted=0")
    Integer currentPointsBalance(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_points_ledger
              (user_id,biz_no,biz_type,points,balance_after,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{bizNo},#{bizType},#{points},#{balanceAfter},NOW(),NOW(),0)
            """)
    int insertPointsLedger(
            @Param("userId") Long userId,
            @Param("bizNo") String bizNo,
            @Param("bizType") String bizType,
            @Param("points") int points,
            @Param("balanceAfter") int balanceAfter);

    @Insert("""
            INSERT INTO nx_growth_spin_ticket
              (ticket_id,user_id,source_type,source_id,status,created_at,updated_at,is_deleted)
            VALUES
              (#{ticketId},#{userId},#{sourceType},#{sourceId},'AVAILABLE',NOW(),NOW(),0)
            """)
    int insertSpinTicket(
            @Param("ticketId") String ticketId,
            @Param("userId") Long userId,
            @Param("sourceType") String sourceType,
            @Param("sourceId") String sourceId);

    @Select("SELECT id FROM nx_mission WHERE mission_type='DAILY' AND status=1 AND is_deleted=0 ORDER BY id LIMIT 1")
    Long dailyMissionId();

    @Select("SELECT current_value FROM nx_growth_checkin_rule WHERE rule_key=#{ruleKey} AND is_deleted=0 LIMIT 1")
    String checkInRule(@Param("ruleKey") String ruleKey);

    @Insert("""
            INSERT IGNORE INTO nx_user_streak
              (user_id,current_streak,longest_streak,streak_savers,created_at,updated_at,is_deleted)
            VALUES (#{userId},0,0,1,NOW(),NOW(),0)
            """)
    int ensureUserStreak(@Param("userId") Long userId);

    @Select("""
            SELECT current_streak currentStreak,longest_streak longestStreak,
                   streak_savers streakSavers,last_check_in_date lastCheckInDate
              FROM nx_user_streak WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE
            """)
    StreakState lockStreak(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_streak
               SET current_streak=#{restoredStreak},
                   streak_savers=streak_savers-1,
                   last_check_in_date=#{effectiveLastCheckInDate},
                   updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0 AND streak_savers>0
               AND last_check_in_date<#{effectiveLastCheckInDate}
            """)
    int useStreakSaver(
            @Param("userId") Long userId,
            @Param("restoredStreak") int restoredStreak,
            @Param("effectiveLastCheckInDate") LocalDate effectiveLastCheckInDate);

    @Insert("""
            INSERT IGNORE INTO nx_daily_check_in
              (user_id,mission_id,check_in_date,base_points,reward_multiplier,bonus_points,
                 streak_bonus_points,reward_points,power_up_multiplier,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{missionId},#{checkInDate},#{basePoints},#{multiplier},#{bonusPoints},
                 #{streakBonusPoints},#{rewardPoints},#{powerUpMultiplier},NOW(),NOW(),0)
            """)
    int insertCheckIn(
            @Param("userId") Long userId,
            @Param("missionId") Long missionId,
            @Param("checkInDate") LocalDate checkInDate,
            @Param("basePoints") int basePoints,
            @Param("multiplier") BigDecimal multiplier,
            @Param("bonusPoints") int bonusPoints,
            @Param("streakBonusPoints") int streakBonusPoints,
            @Param("rewardPoints") int rewardPoints,
            @Param("powerUpMultiplier") BigDecimal powerUpMultiplier);

    @Select("""
            SELECT COALESCE(MAX(CAST(p.effect_value AS DECIMAL(12,4))),1)
              FROM nx_user_streak_power_up u JOIN nx_streak_power_up p ON p.id=u.power_up_id
             WHERE u.user_id=#{userId} AND u.power_up_status='ACTIVATED' AND u.is_deleted=0
               AND p.status=1 AND p.is_deleted=0 AND p.effect_type='CHECKIN_MULTIPLIER'
            """)
    BigDecimal activeCheckInMultiplier(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_streak_power_up u JOIN nx_streak_power_up p ON p.id=u.power_up_id
               SET u.power_up_status='EXPIRED',u.expires_at=NOW(),u.updated_at=NOW()
             WHERE u.user_id=#{userId} AND u.power_up_status='ACTIVATED' AND u.is_deleted=0
               AND p.effect_type='CHECKIN_MULTIPLIER'
            """)
    int expireCheckInBoost(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_streak_power_up SET power_up_status='ACTIVATED',unlocked_at=NOW(),activated_at=NOW(),
                   expires_at=NULL,updated_at=NOW()
             WHERE user_id=#{userId} AND power_up_id=#{powerUpId} AND power_up_status='EXPIRED' AND is_deleted=0
            """)
    int reactivateCheckInBoost(@Param("userId") Long userId, @Param("powerUpId") Long powerUpId);

    @Update("""
            UPDATE nx_user_streak
               SET current_streak=#{currentStreak},longest_streak=GREATEST(longest_streak,#{currentStreak}),
                   last_check_in_date=#{checkInDate},updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0
            """)
    int updateStreak(
            @Param("userId") Long userId,
            @Param("currentStreak") int currentStreak,
            @Param("checkInDate") LocalDate checkInDate);

    @Select("""
            SELECT m.id milestoneId,m.milestone_day milestoneDay,m.reward_type rewardType,
                   m.reward_amount rewardAmount,m.badge_achievement_code badgeCode
              FROM nx_streak_milestone m
              JOIN nx_user_streak s ON s.user_id=#{userId} AND s.is_deleted=0 AND s.current_streak>=m.milestone_day
              LEFT JOIN nx_user_streak_milestone u
                ON u.user_id=#{userId} AND u.milestone_day=m.milestone_day AND u.is_deleted=0
             WHERE m.id=#{milestoneId} AND m.status=1 AND m.is_deleted=0
               AND (u.id IS NULL OR UPPER(u.claim_status)<>'CLAIMED')
             LIMIT 1 FOR UPDATE
            """)
    DailyMilestone lockClaimableDailyMilestone(
            @Param("userId") Long userId, @Param("milestoneId") Long milestoneId);

    @Insert("""
            INSERT INTO nx_user_streak_milestone
              (user_id,milestone_id,milestone_day,reward_type,reward_amount,claim_status,claimed_at,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{row.milestoneId},#{row.milestoneDay},#{row.rewardType},#{row.rewardAmount},'CLAIMED',NOW(),NOW(),NOW(),0)
            ON DUPLICATE KEY UPDATE
              milestone_id=VALUES(milestone_id),reward_type=VALUES(reward_type),reward_amount=VALUES(reward_amount),
              claim_status='CLAIMED',claimed_at=NOW(),updated_at=NOW(),is_deleted=0
            """)
    int claimDailyMilestone(@Param("userId") Long userId, @Param("row") DailyMilestone row);

    @Select("""
            SELECT r.milestone_id milestoneId,r.threshold_usdt thresholdUsdt,r.reward_nex rewardNex,
                   COALESCE((SELECT SUM(e.amount) FROM nx_visible_earning_event e
                              WHERE e.user_id=#{userId} AND e.asset='USDT'
                                AND UPPER(e.status) IN ('POSTED','SUCCESS') AND e.is_deleted=0),0) lifetimeEarningsUsdt
              FROM nx_earning_milestone_rule r
             WHERE r.status=1 AND r.is_deleted=0
               AND r.threshold_usdt<=COALESCE((SELECT SUM(e.amount) FROM nx_visible_earning_event e
                                                WHERE e.user_id=#{userId} AND e.asset='USDT'
                                                  AND UPPER(e.status) IN ('POSTED','SUCCESS') AND e.is_deleted=0),0)
               AND NOT EXISTS (SELECT 1 FROM nx_earning_milestone m
                                WHERE m.user_id=#{userId} AND m.milestone_id=r.milestone_id AND m.is_deleted=0)
             ORDER BY r.threshold_usdt,r.id FOR UPDATE
            """)
    List<EarningMilestone> lockEligibleEarningMilestones(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_earning_milestone
              (user_id,milestone_id,threshold_usdt,reward_nex,status,event_no,achieved_at,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{row.milestoneId},#{row.thresholdUsdt},#{row.rewardNex},'FIRED',#{eventNo},NOW(),NOW(),NOW(),0)
            """)
    int insertEarningMilestone(
            @Param("userId") Long userId,
            @Param("row") EarningMilestone row,
            @Param("eventNo") String eventNo);

    @Select("""
            SELECT COALESCE(s.current_streak,0) currentStreak,
                   COALESCE(s.longest_streak,0) longestStreak,
                   COALESCE(s.streak_savers,0) streakSavers,
                   s.last_check_in_date lastCheckInDate,
                   EXISTS(SELECT 1 FROM nx_daily_check_in c
                           WHERE c.user_id=#{userId} AND c.check_in_date=#{today} AND c.is_deleted=0) checkedInToday
              FROM (SELECT #{userId} user_id) anchor
              LEFT JOIN nx_user_streak s ON s.user_id=anchor.user_id AND s.is_deleted=0
            """)
    Map<String, Object> pointState(@Param("userId") Long userId, @Param("today") LocalDate today);

    @Select("""
            SELECT rule_key `key`,current_value `value`
              FROM nx_growth_checkin_rule
             WHERE is_deleted=0
             ORDER BY sort_order,id
            """)
    List<Map<String, Object>> checkInRuleState();

    @Select("""
            SELECT p.id powerUpId,p.power_up_code powerUpCode,p.power_up_name name,
                   p.unlock_streak_days unlockStreakDays,p.target_path targetPath,
                   p.effect_type effectType,p.effect_value effectValue,
                   CASE WHEN UPPER(COALESCE(u.power_up_status,''))='ACTIVATED' THEN 'ACTIVATED'
                        WHEN COALESCE(s.current_streak,0)>=p.unlock_streak_days THEN 'AVAILABLE'
                        ELSE 'LOCKED' END status
              FROM nx_streak_power_up p
              LEFT JOIN nx_user_streak s ON s.user_id=#{userId} AND s.is_deleted=0
              LEFT JOIN nx_user_streak_power_up u
                ON u.user_id=#{userId} AND u.power_up_code=p.power_up_code AND u.is_deleted=0
             WHERE p.status=1 AND p.is_deleted=0
             ORDER BY p.sort_order,p.unlock_streak_days,p.id
            """)
    List<Map<String, Object>> streakPowerUpState(@Param("userId") Long userId);

    @Select("""
            SELECT CONCAT(LEFT(u.nickname,1),'***') name,u.country_code countryCode,
                   s.current_streak streak
              FROM nx_user_streak s
              JOIN nx_user u ON u.id=s.user_id AND u.status='ACTIVE' AND u.is_deleted=0
                                    AND COALESCE(u.sandbox,0)=0
             WHERE s.current_streak>0 AND s.is_deleted=0
             ORDER BY s.current_streak DESC,s.longest_streak DESC,u.created_at,s.user_id
             LIMIT 5
            """)
    List<Map<String, Object>> topStreakers();

    @Select("""
            SELECT a.achievement_code achievementCode,
                   a.achievement_name name,
                   COALESCE(a.description,'') description,
                   UPPER(a.category) category,
                   COALESCE(a.icon_key,'') iconKey,
                   COALESCE(a.accent_color,'') accentColor,
                   a.reward_points rewardPoints,
                   CASE WHEN ua.id IS NULL THEN 'LOCKED' ELSE 'UNLOCKED' END status,
                   ua.unlocked_at unlockedAt
              FROM nx_achievement a
              LEFT JOIN nx_user_achievement ua
                ON ua.user_id=#{userId}
               AND ua.achievement_code=a.achievement_code
               AND ua.is_deleted=0
             WHERE a.is_deleted=0
               AND (a.status=1 OR ua.id IS NOT NULL)
             ORDER BY a.category,a.sort_order,a.id
            """)
    List<Map<String, Object>> achievementState(@Param("userId") Long userId);

    @Select("""
            SELECT p.id powerUpId,p.power_up_code powerUpCode,
                   p.badge_achievement_code badgeCode,p.duration_days durationDays,
                   p.target_path targetPath
              FROM nx_streak_power_up p
              JOIN nx_user_streak s
                ON s.user_id=#{userId} AND s.is_deleted=0
               AND s.current_streak>=p.unlock_streak_days
              LEFT JOIN nx_user_streak_power_up u
                ON u.user_id=#{userId} AND u.power_up_code=p.power_up_code AND u.is_deleted=0
             WHERE p.id=#{powerUpId} AND p.status=1 AND p.is_deleted=0
               AND (u.id IS NULL OR UPPER(u.power_up_status)<>'ACTIVATED')
             LIMIT 1 FOR UPDATE
            """)
    StreakPowerUp lockActivatablePowerUp(
            @Param("userId") Long userId, @Param("powerUpId") Long powerUpId);

    @Insert("""
            INSERT IGNORE INTO nx_user_streak_power_up
              (user_id,power_up_id,power_up_code,power_up_status,unlocked_at,activated_at,
               expires_at,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{row.powerUpId},#{row.powerUpCode},'ACTIVATED',NOW(),NOW(),
               CASE WHEN #{row.durationDays}>0 THEN DATE_ADD(NOW(),INTERVAL #{row.durationDays} DAY) ELSE NULL END,
               NOW(),NOW(),0)
            """)
    int activatePowerUp(@Param("userId") Long userId, @Param("row") StreakPowerUp row);

    @Select("""
            SELECT m.id milestoneId,m.milestone_day milestoneDay,m.reward_type rewardType,
                   m.reward_amount rewardAmount,m.badge_achievement_code badgeCode,
                   CASE WHEN UPPER(COALESCE(u.claim_status,''))='CLAIMED' THEN 'CLAIMED'
                        WHEN COALESCE(s.current_streak,0)>=m.milestone_day THEN 'CLAIMABLE'
                        ELSE 'LOCKED' END status
              FROM nx_streak_milestone m
              LEFT JOIN nx_user_streak s ON s.user_id=#{userId} AND s.is_deleted=0
              LEFT JOIN nx_user_streak_milestone u
                ON u.user_id=#{userId} AND u.milestone_day=m.milestone_day AND u.is_deleted=0
             WHERE m.status=1 AND m.is_deleted=0
             ORDER BY m.milestone_day,m.id
            """)
    List<Map<String, Object>> dailyMilestoneState(@Param("userId") Long userId);

    @Select("""
            SELECT r.milestone_id milestoneId,r.threshold_usdt thresholdUsdt,r.reward_nex rewardNex,
                   COALESCE((SELECT SUM(e.amount) FROM nx_visible_earning_event e
                              WHERE e.user_id=#{userId} AND e.asset='USDT'
                                AND UPPER(e.status) IN ('POSTED','SUCCESS') AND e.is_deleted=0),0) lifetimeEarningsUsdt,
                   CASE WHEN m.id IS NOT NULL THEN UPPER(m.status)
                        WHEN r.threshold_usdt<=COALESCE((SELECT SUM(e.amount) FROM nx_visible_earning_event e
                                                         WHERE e.user_id=#{userId} AND e.asset='USDT'
                                                           AND UPPER(e.status) IN ('POSTED','SUCCESS') AND e.is_deleted=0),0)
                          THEN 'CLAIMABLE' ELSE 'LOCKED' END status,m.achieved_at achievedAt
              FROM nx_earning_milestone_rule r
              LEFT JOIN nx_earning_milestone m
                ON m.user_id=#{userId} AND m.milestone_id=r.milestone_id AND m.is_deleted=0
             WHERE r.status=1 AND r.is_deleted=0
             ORDER BY r.threshold_usdt,r.id
            """)
    List<Map<String, Object>> earningMilestoneState(@Param("userId") Long userId);

    String VOUCHER_RULE_FIELDS = """
                   v.voucher_name voucherName,v.voucher_type voucherType,
                   v.amount_usd amountUsd,v.percent_value percentValue,v.min_purchase_usd minPurchaseUsd,
                   v.max_discount_usd maxDiscountUsd,v.applicable_skus applicableSkus,
                   v.audience,v.claim_surfaces claimSurfaces,
                   v.popup_enabled popupEnabled,v.stack_with_trial stackWithTrial,
                   v.popup_delay_ms popupDelayMs,v.popup_cooldown_hours popupCooldownHours,
                   v.popup_max_per_session popupMaxPerSession,v.popup_cadence_enabled popupCadenceEnabled,
                   v.stack_with_others stackWithOthers,v.splittable
            """;

    String VOUCHER_LIVE_FIELDS = """
                   v.voucher_id voucherId,v.start_at startAt,v.end_at endAt,
                   COALESCE(ps.last_seen_at,0) popupLastSeenAt,
                   COALESCE(ps.session_count,0) popupSessionCount,
                   v.status definitionStatus,v.is_deleted definitionDeleted,
                   v.wheel_only wheelOnly,
                   v.issuance_limit issuanceLimit,
                   CASE WHEN v.issuance_limit>0 THEN (
                     SELECT COUNT(1) FROM nx_growth_voucher_grant issued
                      WHERE issued.voucher_id=v.voucher_id AND issued.is_deleted=0
                   ) ELSE 0 END issuedCount,
                   g.grant_id grantId,COALESCE(g.status,'UNCLAIMED') grantStatus,g.used_order_no usedOrderNo
            """;

    String VOUCHER_STATE_SOURCE = """
              FROM nx_growth_voucher v
              LEFT JOIN nx_voucher_popup_state ps
                ON ps.user_id=#{userId} AND ps.voucher_id=v.voucher_id
              LEFT JOIN nx_growth_voucher_grant g
                ON g.id = (
                  SELECT gg.id
                    FROM nx_growth_voucher_grant gg
                   WHERE gg.voucher_id=v.voucher_id
                     AND gg.user_id=#{userId}
                     AND gg.is_deleted=0
                   ORDER BY CASE UPPER(gg.status)
                              WHEN 'AVAILABLE' THEN 0
                              WHEN 'USED' THEN 1
                              WHEN 'REVOKED' THEN 2
                              ELSE 3
                            END,
                            gg.granted_at,gg.id
                   LIMIT 1
                )
             WHERE g.id IS NOT NULL
                OR (v.is_deleted=0 AND LOWER(v.status)='active'
                    AND (v.start_at=0 OR v.start_at<=#{nowMillis})
                    AND (v.end_at=0 OR v.end_at>=#{nowMillis}))
             ORDER BY v.updated_at DESC,v.id DESC
            """;

    @Select("SELECT " + VOUCHER_RULE_FIELDS + ", " + VOUCHER_LIVE_FIELDS + VOUCHER_STATE_SOURCE)
    List<Map<String, Object>> voucherState(
            @Param("userId") Long userId, @Param("nowMillis") long nowMillis);

    @Select("SELECT v.voucher_id voucherId,v.version definitionVersion, " + VOUCHER_RULE_FIELDS
            + " FROM nx_growth_voucher v")
    List<Map<String, Object>> voucherRules();

    @Select("SELECT v.version definitionVersion, " + VOUCHER_LIVE_FIELDS + VOUCHER_STATE_SOURCE)
    List<Map<String, Object>> voucherLiveState(
            @Param("userId") Long userId, @Param("nowMillis") long nowMillis);

    /**
     * Sandbox reads the operator-owned voucher definitions but joins only the
     * run/user-scoped popup facts. No production grant or popup state is read.
     */
    @Select("""
            SELECT v.voucher_id voucherId,v.voucher_name voucherName,v.voucher_type voucherType,
                   v.amount_usd amountUsd,v.percent_value percentValue,v.min_purchase_usd minPurchaseUsd,
                   v.max_discount_usd maxDiscountUsd,v.applicable_skus applicableSkus,
                   v.audience,v.claim_surfaces claimSurfaces,v.start_at startAt,v.end_at endAt,
                   v.popup_enabled popupEnabled,v.stack_with_trial stackWithTrial,
                   v.popup_delay_ms popupDelayMs,v.popup_cooldown_hours popupCooldownHours,
                   v.popup_max_per_session popupMaxPerSession,v.popup_cadence_enabled popupCadenceEnabled,
                   COALESCE(ps.last_seen_at,0) popupLastSeenAt,
                   COALESCE(ps.session_count,0) popupSessionCount,
                   v.stack_with_others stackWithOthers,v.splittable,
                   v.status definitionStatus,v.is_deleted definitionDeleted,
                   COALESCE(ps.claim_status,'UNCLAIMED') grantStatus,ps.claim_id grantId,NULL usedOrderNo
              FROM nx_growth_voucher v
              LEFT JOIN nx_voucher_popup_sandbox_state ps
                ON ps.run_id=#{runId} AND ps.user_id=#{userId} AND ps.voucher_id=v.voucher_id
             WHERE v.wheel_only=0
               AND (UPPER(COALESCE(ps.claim_status,'UNCLAIMED')) <> 'UNCLAIMED'
                 OR (v.is_deleted=0 AND LOWER(v.status)='active'
                   AND (v.start_at=0 OR v.start_at<=#{nowMillis})
                   AND (v.end_at=0 OR v.end_at>=#{nowMillis})))
             ORDER BY v.updated_at DESC,v.id DESC
            """)
    List<Map<String, Object>> voucherStateSandbox(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("nowMillis") long nowMillis);

    @Select("""
            SELECT v.voucher_id voucherId,v.audience
              FROM nx_growth_voucher v
             WHERE v.voucher_id=#{voucherId} AND v.is_deleted=0 AND LOWER(v.status)='active'
               AND v.wheel_only=0
               AND (v.start_at=0 OR v.start_at<=#{nowMillis})
               AND (v.end_at=0 OR v.end_at>=#{nowMillis})
               AND (v.claim_surfaces IS NULL OR JSON_LENGTH(v.claim_surfaces)=0
                    OR JSON_CONTAINS(v.claim_surfaces,JSON_QUOTE(#{surface})))
             LIMIT 1 FOR UPDATE
            """)
    VoucherClaimDefinition lockSandboxClaimableVoucher(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId,
            @Param("surface") String surface,
            @Param("nowMillis") long nowMillis);

    String SANDBOX_VOUCHER_CLAIM_SQL = """
            SELECT claim_id grantId,claim_status grantStatus,claim_idempotency_key idempotencyKey
              FROM nx_voucher_popup_sandbox_state
             WHERE run_id=#{runId} AND user_id=#{userId} AND voucher_id=#{voucherId}
             LIMIT 1
            """;

    @Select(SANDBOX_VOUCHER_CLAIM_SQL)
    SandboxVoucherClaim findSandboxVoucherClaim(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId);

    @Select(SANDBOX_VOUCHER_CLAIM_SQL + " FOR UPDATE")
    SandboxVoucherClaim lockSandboxVoucherClaim(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId);

    @Insert("""
            INSERT IGNORE INTO nx_voucher_popup_sandbox_state
              (run_id,user_id,voucher_id,last_seen_at,session_count,version,claim_status,claim_id,claim_idempotency_key)
            VALUES (#{runId},#{userId},#{voucherId},0,0,0,'AVAILABLE',#{grantId},#{idempotencyKey})
            """)
    int insertSandboxVoucherClaim(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId,
            @Param("grantId") String grantId,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("nowMillis") long nowMillis);

    @Update("""
            UPDATE nx_voucher_popup_sandbox_state
               SET claim_status='AVAILABLE',claim_id=#{grantId},claim_idempotency_key=#{idempotencyKey},
                   version=version+1,updated_at=CURRENT_TIMESTAMP
             WHERE run_id=#{runId} AND user_id=#{userId} AND voucher_id=#{voucherId}
               AND UPPER(COALESCE(claim_status,'UNCLAIMED'))='UNCLAIMED'
            """)
    int claimExistingSandboxVoucher(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId,
            @Param("grantId") String grantId,
            @Param("idempotencyKey") String idempotencyKey);

    @Insert("INSERT INTO nx_voucher_popup_state (user_id,voucher_id,last_seen_at,session_count,version) VALUES (#{userId},#{voucherId},#{nowMillis},1,0) "
            + "ON DUPLICATE KEY UPDATE last_seen_at=#{nowMillis},session_count=session_count+1,version=version+1")
    int markVoucherPopupSeen(@Param("userId") Long userId, @Param("voucherId") String voucherId, @Param("nowMillis") long nowMillis);

    @Insert("INSERT INTO nx_voucher_popup_sandbox_state (run_id,user_id,voucher_id,last_seen_at,session_count,version) "
            + "VALUES (#{runId},#{userId},#{voucherId},#{nowMillis},1,0) "
            + "ON DUPLICATE KEY UPDATE last_seen_at=#{nowMillis},session_count=session_count+1,version=version+1")
    int markVoucherPopupSeenSandbox(
            @Param("runId") String runId,
            @Param("userId") Long userId,
            @Param("voucherId") String voucherId,
            @Param("nowMillis") long nowMillis);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "AND COALESCE(sandbox,0)=1 LIMIT 1")
    Long findSandboxUser(@Param("userId") Long userId);

    record Attribution(String phase, Integer accountAgeMonths, String cohort) {
    }

    record VoucherClaimDefinition(String voucherId, String audience) {
    }

    record SandboxVoucherClaim(String grantId, String grantStatus, String idempotencyKey) {
    }

    record WeeklyQuestCredit(String bizNo, BigDecimal amount) {}

    record QuestReward(
            Long missionId, String questCode, String layer, BigDecimal rewardNex, String instanceKey,
            String triReward, Long accountAgeHours, Long eligibilityHours) {
        public QuestReward(Long missionId, String questCode, String layer, BigDecimal rewardNex) {
            this(missionId, questCode, layer, rewardNex, "TEST-INSTANCE", null, 0L, 72L);
        }

        public QuestReward(Long missionId, String questCode, String layer, BigDecimal rewardNex, String instanceKey) {
            this(missionId, questCode, layer, rewardNex, instanceKey, null, 0L, 72L);
        }
    }

    record QuestClaimState(String missionStatus, Integer definitionStatus, Integer expired) {
    }

    record DayOneQuestState(Long missionId, String missionStatus) {
    }

    record DayOneSnapshot(
            Long instanceId,
            String instanceKey,
            String snapshotStatus,
            java.time.LocalDateTime enteredAt,
            Integer eligibilityHours,
            Integer fullRewardHours,
            java.time.LocalDateTime eligibleUntil,
            String triReward,
            BigDecimal questBonusMultiplier,
            Integer rhythmMonth,
            Integer requiredTaskCount) {
    }

    record DayOneSnapshotQuestState(String questCode, String missionStatus) {
    }

    record EventReward(
            Long questId,
            String eventCode,
            Integer targetValue,
            String rewardType,
            BigDecimal rewardAmount,
            String badgeCode) {
        public String normalizedRewardType() {
            return rewardType == null ? "" : rewardType.trim().toUpperCase(Locale.ROOT);
        }
    }

    record StreakState(
            Integer currentStreak, Integer longestStreak, Integer streakSavers, LocalDate lastCheckInDate) {
    }

    record DailyMilestone(
            Long milestoneId,
            Integer milestoneDay,
            String rewardType,
            BigDecimal rewardAmount,
            String badgeCode) {
    }

    record EarningMilestone(
            String milestoneId, BigDecimal thresholdUsdt, BigDecimal rewardNex, BigDecimal lifetimeEarningsUsdt) {
    }

    record StreakPowerUp(
            Long powerUpId, String powerUpCode, String badgeCode, Integer durationDays, String targetPath) {
    }
}
