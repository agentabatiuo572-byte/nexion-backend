package ffdd.opsconsole.bi.mapper;

import ffdd.opsconsole.auth.application.SessionClient;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ClientDownloadMapper {
    String REGISTRATION_DAY = "DATE(" + BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD
            + "u.created_at" + BusinessPeriodSql.Legacy.BUSINESS_TIME_MID
            + "u.created_at" + BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + ")";
    String FIRST_OPEN_AT_STORAGE = "DATE_ADD(f.received_at, INTERVAL "
            + BusinessPeriodSql.STORAGE_OFFSET_MINUTES + " MINUTE)";
    String FIRST_OPEN_DAY = "DATE(" + BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD
            + FIRST_OPEN_AT_STORAGE + BusinessPeriodSql.Legacy.BUSINESS_TIME_MID
            + FIRST_OPEN_AT_STORAGE + BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + ")";

    @Select("SELECT kind, started_at AS startedAt FROM nx_client_reporting_start")
    List<ReportingStart> reportingStarts();

    @Select("SELECT " + REGISTRATION_DAY + " AS day, " + SessionClient.REGISTRATION_PLATFORM_SQL
            + """
             AS category, COUNT(*) AS amount
            FROM nx_user u LEFT JOIN nx_user_registration_origin o ON o.user_id=u.id
            WHERE u.is_deleted=0 AND u.sandbox=0 AND u.created_at>=#{from} AND u.created_at<#{to}
            GROUP BY day, category
            """)
    List<DailyCount> registrations(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Select("SELECT " + FIRST_OPEN_DAY + """
             AS day, LOWER(f.platform) AS category, COUNT(*) AS amount
            FROM nx_app_first_open f
            WHERE f.received_at>=#{fromUtc} AND f.received_at<#{toUtc}
            GROUP BY day, category
            """)
    List<DailyCount> firstOpens(@Param("fromUtc") LocalDateTime fromUtc, @Param("toUtc") LocalDateTime toUtc);

    @Select("""
            SELECT biz_date AS day, LOWER(target) AS category, COUNT(*) AS amount
            FROM nx_h5_download_click
            WHERE biz_date>=#{from} AND biz_date<=#{to}
            GROUP BY day, category
            """)
    List<DailyCount> h5Clicks(@Param("from") LocalDate from, @Param("to") LocalDate to);

    record DailyCount(LocalDate day, String category, long amount) {}
    record ReportingStart(String kind, LocalDateTime startedAt) {}
}
