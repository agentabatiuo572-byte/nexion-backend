package ffdd.opsconsole.content.mapper;

import java.util.List;
import java.util.Map;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.SupportAgentAssignmentEntity;
import org.apache.ibatis.annotations.Select;

/** One SQL projection defines counts and filters; LIMIT is applied after authorization. */
public interface SupportWorkbenchMapper extends BaseMapper<SupportAgentAssignmentEntity> {
    String PENDING = """
        FROM nx_conversation c JOIN nx_conversation_message m ON m.conversation_no=c.conversation_no
        LEFT JOIN nx_support_reply_cursor r ON r.conversation_no=c.conversation_no
        WHERE c.is_deleted=0 AND m.is_deleted=0 AND m.sender_type='user'
          AND m.id&gt;COALESCE(r.through_message_id,0)
        """;
    String OPEN_ONLY = " <if test='severeOnly'> AND c.archived=0 </if> ";
    String PENDING_FOR_USER = PENDING + " AND c.user_id=u.id " + OPEN_ONLY;
    String TARGET_CONVERSATION = """
        <choose><when test='severeOnly'>
          GROUP BY c.conversation_no ORDER BY MIN(m.created_at),MIN(m.id)
        </when><otherwise>ORDER BY m.id DESC</otherwise></choose> LIMIT 1
        """;
    String DETAIL_FIELDS = """
            u.avatar_url customerAvatarKey,a.version assignmentVersion,a.agent_admin_id agentAdminId,
            COALESCE(NULLIF(TRIM(ad.nickname),''),ad.username) agentName,ad.username agentAccount,
            av.avatar_asset_id advisorAvatarAssetId,av.avatar_version advisorAvatarVersion,
            COALESCE(p.version,1) preferenceVersion,p.reason stoppedReason,
            (SELECT c.id FROM nx_support_maintenance_cycle c WHERE c.assignment_id=a.id AND c.status='OPEN') openCycleId,
            (SELECT c.conversation_no
        """ + PENDING_FOR_USER + TARGET_CONVERSATION + ") pendingConversationNo,(SELECT "
            + "<choose><when test='severeOnly'>MAX(m.id)</when><otherwise>m.id</otherwise></choose> "
            + PENDING_FOR_USER + TARGET_CONVERSATION + ") pendingThroughMessageId,";
    String PROJECTION = """
        <bind name="severeOnly" value="_parameter.containsKey('filter') and filter == 'SEVERE_OVERDUE'"/>
        <bind name="pageStateOnly" value="_parameter.containsKey('pageStateRequest') and pageStateRequest"/>
        WITH facts AS (
          SELECT u.id customerId,CAST(u.id AS CHAR) customerNo,u.nickname,
            a.id assignmentId,a.starts_at assignmentStartsAt,COALESCE(p.enabled,1) enabled,
        """ + "<if test='!pageStateOnly'>" + DETAIL_FIELDS + "</if>" + """
            (SELECT MAX(e.occurred_at) FROM nx_support_activity_event e
              WHERE e.customer_id=u.id AND e.occurred_at &lt;= #{evaluatedAt}) lastEffectiveAt,
            (SELECT MAX(e.executed_at) FROM nx_support_maintenance_execution e
              WHERE e.assignment_id=a.id) lastExecutionAt,
            (SELECT MAX(c.closed_at) FROM nx_support_maintenance_cycle c
              WHERE c.assignment_id=a.id AND c.status='SUCCEEDED') lastSucceededAt,
            (SELECT COUNT(*)
        """ + PENDING_FOR_USER + ") pendingReplyCount," + """
            <if test='severeOnly'>
            (SELECT MIN(m.created_at)
        """ + PENDING_FOR_USER + """
            ) severeSince,
            </if>
            NOT EXISTS(SELECT 1 FROM nx_support_human_message h
              WHERE h.assignment_id=a.id AND h.customer_id=u.id AND h.actor_type='ADMIN'
                AND h.actor_id=a.agent_admin_id) firstContact
          FROM nx_user u JOIN nx_support_agent_user_assignment a
            ON a.user_id=u.id AND a.status='ACTIVE' AND a.is_deleted=0
              AND a.ends_at IS NULL AND a.starts_at &lt;= UTC_TIMESTAMP(6)
          JOIN nx_user scope_customer ON scope_customer.id=u.id
          JOIN nx_admin ad ON ad.id=a.agent_admin_id
          <if test="!pageStateOnly">
            LEFT JOIN nx_admin_account_state av ON av.admin_id=a.agent_admin_id AND av.is_deleted=0
          </if>
          LEFT JOIN nx_support_maintenance_preference p ON p.customer_id=u.id
          WHERE u.is_deleted=0
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + """
          <if test='customerId != null'>AND u.id=#{customerId}</if>
          <if test='severeOnly'>AND u.sandbox=0</if>
          <if test="_parameter.containsKey('teamView') and teamView">
            AND u.sandbox=0
            <if test='teamPageIds != null'>
              AND u.id IN <foreach collection='teamPageIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </if>
          </if>
          <if test="pageStateOnly">LIMIT 18446744073709551615</if>
        ), classified AS (
          SELECT facts.*,(pendingReplyCount&gt;0) waitingReply,
            CASE WHEN #{dormantCutoff} IS NOT NULL AND lastEffectiveAt &gt; #{dormantCutoff} THEN 'ACTIVE'
                 WHEN #{dormantCutoff} IS NOT NULL AND lastEffectiveAt IS NOT NULL
                   AND #{coverageStartAt} &lt;= #{dormantCutoff} THEN 'DORMANT' ELSE 'UNKNOWN' END activityStatus,
            CASE WHEN #{windowCutoff} IS NOT NULL AND lastEffectiveAt &gt;= #{windowCutoff} THEN 'ACTIVE'
                 WHEN #{windowCutoff} IS NOT NULL AND #{coverageStartAt} &lt;= #{windowCutoff}
                   THEN 'INACTIVE' ELSE 'UNKNOWN' END windowStatus,
        """ + SupportMaintenanceMapper.NEXT_DUE_AT + """
            nextDueAt
          FROM facts
        ), customers AS (
          SELECT classified.*,
            (enabled=1 AND #{maintenanceDays} IS NOT NULL AND (lastExecutionAt IS NULL OR nextDueAt &lt;= #{evaluatedAt})) due
          FROM classified
          <if test="pageStateOnly">LIMIT 18446744073709551615</if>
        )
        """;
    String FILTER = """
        WHERE 1=1
        <if test='keyword != null'>AND (nickname LIKE CONCAT('%',#{keyword},'%')
          OR customerNo LIKE CONCAT('%',#{keyword},'%')
          OR CONCAT('U',LPAD(customerNo,GREATEST(8,LENGTH(customerNo)),'0')) LIKE CONCAT('%',#{keyword},'%')
          OR EXISTS (SELECT 1 FROM nx_user keyword_user WHERE keyword_user.id=customers.customerId
            AND keyword_user.phone LIKE CONCAT('%',#{keyword},'%')))</if>
        <choose>
          <when test='filter == "WINDOW_ACTIVE"'>AND windowStatus='ACTIVE'</when>
          <when test='filter == "ACTIVE"'>AND activityStatus='ACTIVE'</when>
          <when test='filter == "DORMANT"'>AND activityStatus='DORMANT'</when>
          <when test='filter == "UNKNOWN"'>AND activityStatus='UNKNOWN'</when>
          <when test='filter == "DUE"'>AND due=1</when>
          <when test='filter == "WAITING_REPLY"'>AND waitingReply=1</when>
          <when test='filter == "SEVERE_OVERDUE"'>AND severeSince &lt;= #{severeCutoff}</when>
          <when test='filter == "FIRST_CONTACT"'>AND firstContact=1 AND enabled=1</when>
          <when test='filter == "STOPPED"'>AND enabled=0</when>
          <when test='filter == "TODO"'>AND (due=1 OR waitingReply=1 OR (firstContact=1 AND enabled=1))</when>
          <when test='filter == "WITHDRAWING"'>AND
        """ + ffdd.opsconsole.finance.mapper.SupportListFundsSql.CUSTOMER_WITHDRAWING + """
          </when>
        </choose>
        """;

    String OVERVIEW = """
        SELECT COUNT(*) boundTotal,COALESCE(SUM(windowStatus='ACTIVE'),0) knownActiveCount,
          COALESCE(SUM(windowStatus='UNKNOWN'),0) unknownWindowCount,
          COALESCE(SUM(activityStatus='DORMANT'),0) dormantTotal,
          COALESCE(SUM(activityStatus='UNKNOWN'),0) unknownCount,
          COALESCE(SUM(due),0) dueTotal,COALESCE(SUM(waitingReply),0) waitingReplyTotal,
          COALESCE(SUM(firstContact=1 AND enabled=1),0) firstContactTotal,
          COALESCE(SUM(enabled=0),0) stoppedTotal,
          COALESCE(SUM(due=1 OR waitingReply=1 OR (firstContact=1 AND enabled=1)),0) todoTotal
        FROM customers
        """;
    @Select("<script>" + PROJECTION + OVERVIEW + "</script>")
    Map<String,Object> overview(Map<String,Object> query);

    // ALL applies only the keyword. Keep the same facts, availability windows and TODO union as the list.
    @Select("<script>" + PROJECTION + OVERVIEW + FILTER + "</script>")
    Map<String,Object> customerCounts(Map<String,Object> query);

    @Select("<script>" + PROJECTION + "SELECT COUNT(*) FROM customers " + FILTER + "</script>")
    long count(Map<String,Object> query);

    String CUSTOMER_ORDER = """
        ORDER BY <choose><when test='filter == "SEVERE_OVERDUE"'>severeSince,customerId</when>
        <otherwise>waitingReply DESC,nextDueAt IS NOT NULL,nextDueAt,customerId</otherwise></choose>
        """;

    @Select("<script>" + PROJECTION + "SELECT customerId FROM customers " + FILTER + CUSTOMER_ORDER + "</script>")
    List<Long> matchingCustomerIds(Map<String,Object> query);

    // LIMIT prevents MySQL from merging the common state back into each consumer.
    // The left join keeps the unfiltered cards and filtered count even past the last page.
    @Select("<script>" + PROJECTION + ", summary AS (" + OVERVIEW + """
        ), matched AS (
          SELECT customerId,assignmentId,assignmentStartsAt,enabled,lastEffectiveAt,lastExecutionAt,
            lastSucceededAt,pendingReplyCount,firstContact,waitingReply,activityStatus,windowStatus,nextDueAt,due
            <if test='severeOnly'>,severeSince</if>
          FROM customers
        """ + FILTER + " LIMIT 18446744073709551615), page_rows AS (SELECT * FROM matched " + CUSTOMER_ORDER + """
          <if test='!customOrder'>LIMIT #{limit} OFFSET #{offset}</if>)
        SELECT summary.*,(SELECT COUNT(*) FROM matched) filteredTotal,page_rows.*,
          IF(firstContact=1 AND enabled=1,assignmentStartsAt,NULL) firstContactSinceAt,
          IF(due=1,COALESCE(nextDueAt,assignmentStartsAt),NULL) maintenanceDueAt,
          CAST(#{evaluatedAt} AS DATETIME(6)) evaluatedAt
        FROM summary LEFT JOIN page_rows ON TRUE
        """ + CUSTOMER_ORDER + "</script>")
    List<Map<String,Object>> pageState(Map<String,Object> query);

    @Select("""
        <script>
        <bind name="severeOnly" value="filter == 'SEVERE_OVERDUE'"/>
        SELECT u.id customerId, CAST(u.id AS CHAR) customerNo,u.nickname,
        """ + DETAIL_FIELDS + " CONVERT_TZ((SELECT MIN(m.created_at) " + PENDING_FOR_USER + """
        ),@@session.time_zone,'+00:00') waitingReplySinceAt
        FROM nx_support_agent_user_assignment a JOIN nx_user u ON u.id=a.user_id
        JOIN nx_admin ad ON ad.id=a.agent_admin_id
        LEFT JOIN nx_admin_account_state av ON av.admin_id=a.agent_admin_id AND av.is_deleted=0
        LEFT JOIN nx_support_maintenance_preference p ON p.customer_id=u.id
        WHERE a.id IN <foreach collection='assignmentIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        </script>
        """)
    List<Map<String,Object>> pageDetails(Map<String,Object> query);

    @Select("<script>" + PROJECTION + ", page_rows AS (SELECT * FROM customers " + FILTER + CUSTOMER_ORDER + """
          LIMIT #{limit} OFFSET #{offset})
        SELECT page_rows.*,CONVERT_TZ((SELECT MIN(m.created_at)
        """ + PENDING + OPEN_ONLY + """
          AND c.user_id=page_rows.customerId),@@session.time_zone,'+00:00') waitingReplySinceAt,
          IF(firstContact=1 AND enabled=1,assignmentStartsAt,NULL) firstContactSinceAt,
          IF(due=1,COALESCE(nextDueAt,assignmentStartsAt),NULL) maintenanceDueAt,
          CAST(#{evaluatedAt} AS DATETIME(6)) evaluatedAt
        FROM page_rows
        """ + CUSTOMER_ORDER + "</script>")
    List<Map<String,Object>> customers(Map<String,Object> query);

    String EXECUTION_WINDOW = """
          FROM nx_support_maintenance_execution execution
          JOIN nx_admin scope_agent ON scope_agent.id=execution.agent_admin_id
          WHERE executed_at &gt;= #{from} AND executed_at &lt; #{to} AND executed_at &lt;= #{evaluatedAt}
        """ + SupportGroupMapper.AGENT_SCOPE_PREDICATE;

    String SUCCESS_WINDOW = """
          FROM nx_support_maintenance_cycle cycle
          JOIN nx_admin scope_agent ON scope_agent.id=cycle.agent_admin_id
          WHERE cycle.status='SUCCEEDED' AND closed_at &gt;= #{from} AND closed_at &lt; #{to} AND closed_at &lt;= #{evaluatedAt}
        """ + SupportGroupMapper.AGENT_SCOPE_PREDICATE;

    // A westward switch lengthens the final business date in the old-offset segment.
    // Its extra hours still belong to that date until the next version's actual midnight.
    @Select("<script>SELECT LEAST(#{lastDay},DATE(ADDTIME(executed_at,REPLACE(#{businessOffset},'+','')))) day,"
        + "COUNT(*) executionCount " + EXECUTION_WINDOW + " GROUP BY day ORDER BY day</script>")
    List<Map<String,Object>> executionDays(Map<String,Object> query);

    @Select("<script>SELECT LEAST(#{lastDay},DATE(ADDTIME(closed_at,REPLACE(#{businessOffset},'+','')))) day,"
        + "COUNT(*) successfulCycleCount " + SUCCESS_WINDOW + " GROUP BY day ORDER BY day</script>")
    List<Map<String,Object>> successDays(Map<String,Object> query);

    @Select("<script>SELECT COUNT(DISTINCT customer_id) " + SUCCESS_WINDOW + "</script>")
    long successfulCustomers(Map<String,Object> query);

    // Bind the workbench receipt to its current agent/group sets, original bounds and observed watermark.
    @Select("""
        <script>SELECT SHA2(CONCAT_WS('|','maintenance-scope-v1',#{scope.actorId},#{scope.mode},
          COALESCE(#{scope.requestedGroupId},'-'),COALESCE(#{scope.requestedAgentId},'-'),
          #{windowFrom},#{windowTo},#{evaluatedAt},#{calendarKey},
          (SELECT HEX(BIT_XOR(UNHEX(SHA2(scope_agent.id,256)))) FROM nx_admin scope_agent WHERE 1=1
        """ + SupportGroupMapper.AGENT_SCOPE_PREDICATE + """
          ),(SELECT HEX(BIT_XOR(UNHEX(SHA2(scope_group.id,256)))) FROM nx_support_group scope_group WHERE 1=1
        """ + SupportGroupMapper.GROUP_SCOPE_PREDICATE + """
          )),256) FROM nx_support_activity_coverage WHERE id=1 AND #{evaluatedAt} &lt;= observed_through_at</script>
        """)
    String performanceScopeVersion(Map<String,Object> query);

    // Historical totals belong to the executing agent. Only currently readable customers have detail rows.
    String DETAIL_FACTS = """
        WITH period_facts AS (<choose><when test='metric == "EXECUTION"'>
          SELECT execution.id,execution.customer_id customerId,execution.agent_admin_id agentAdminId,
            execution.assignment_id assignmentId,execution.cycle_id cycleId,execution.message_id sourceId,
            execution.executed_at factAt
        """ + EXECUTION_WINDOW + """
          </when><otherwise>
          SELECT cycle.id,cycle.customer_id customerId,cycle.agent_admin_id agentAdminId,
            cycle.assignment_id assignmentId,cycle.id cycleId,cycle.success_event_id sourceId,cycle.closed_at factAt
        """ + SUCCESS_WINDOW + """
          </otherwise></choose>), classified AS (
            SELECT f.*,EXISTS(SELECT 1 FROM nx_user scope_customer WHERE scope_customer.id=f.customerId
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + """
            ) detailVisible FROM period_facts f)
        """;

    // Digest every visible record before pagination. Restricted records contribute only their count.
    @Select("<script>" + DETAIL_FACTS + """
        SELECT COUNT(*) total,COUNT(IF(detailVisible,1,NULL)) visibleCount,
          SHA2(CONCAT_WS('|','maintenance-details-v1',#{scopeVersion},#{metric},COALESCE(#{day},'-'),
            #{from},#{to},#{limit},COUNT(*),COUNT(IF(detailVisible,1,NULL)),
            HEX(BIT_XOR(IF(detailVisible,UNHEX(SHA2(CONCAT_WS('|',id,customerId,agentAdminId,assignmentId,
              cycleId,COALESCE(sourceId,'-'),factAt),256)),NULL)))),256) queryVersion
        FROM classified</script>
        """)
    Map<String,Object> performanceDetailCounts(Map<String,Object> query);

    @Select("<script>" + DETAIL_FACTS + """
        SELECT id,customerId,agentAdminId,assignmentId,cycleId,
          <choose><when test='metric == "EXECUTION"'>sourceId messageId,factAt executedAt</when>
            <otherwise>sourceId successEventId,factAt closedAt</otherwise></choose>
        FROM classified WHERE detailVisible=1 ORDER BY factAt DESC,id DESC LIMIT #{limit} OFFSET #{offset}</script>
        """)
    List<Map<String,Object>> performanceDetails(Map<String,Object> query);
}
