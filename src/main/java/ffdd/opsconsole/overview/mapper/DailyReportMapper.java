package ffdd.opsconsole.overview.mapper;

import ffdd.opsconsole.overview.mapper.BusinessSummaryMapper.DailyMetric;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DailyReportMapper {
    String REMARK_COLUMNS = """
            id,version,start_date AS startDate,end_date AS endDate,name,description,
            created_name AS createdName,created_account AS createdAccount,created_at AS createdAt,
            updated_name AS updatedName,updated_account AS updatedAccount,updated_at AS updatedAt
            """;

    @Select("""
            SELECT biz_date AS date,metric,value FROM nx_business_summary_daily
             WHERE biz_date BETWEEN #{from} AND #{to}
             ORDER BY biz_date DESC
            """)
    List<DailyMetric> metrics(@Param("from") LocalDate from, @Param("to") LocalDate to);

    @Select("SELECT " + REMARK_COLUMNS + """
              FROM nx_daily_report_remark ORDER BY start_date DESC,id DESC
            """)
    List<RemarkRow> remarks();

    @Select("SELECT " + REMARK_COLUMNS + """
              FROM nx_daily_report_remark
             WHERE start_date<=#{to} AND end_date>=#{from}
             ORDER BY start_date DESC,id DESC
            """)
    List<RemarkRow> remarksInRange(@Param("from") LocalDate from, @Param("to") LocalDate to);

    @Select("SELECT lock_key FROM nx_admin_operation_mutex WHERE lock_key='B6_DAILY_REPORT_REMARK' FOR UPDATE")
    String lockRemarks();

    @Select("SELECT " + REMARK_COLUMNS + """
              FROM nx_daily_report_remark WHERE id=#{id}
            """)
    RemarkRow remark(long id);

    @Select("SELECT " + REMARK_COLUMNS + """
              FROM nx_daily_report_remark
             WHERE start_date<=#{to} AND end_date>=#{from} AND id<>#{ownId}
             ORDER BY start_date DESC,id DESC LIMIT 1
            """)
    RemarkRow conflictingRemark(@Param("from") LocalDate from, @Param("to") LocalDate to, @Param("ownId") long ownId);

    @Insert("""
            INSERT INTO nx_daily_report_remark(start_date,end_date,name,description,
                created_name,created_account,created_at,updated_name,updated_account,updated_at)
            VALUES(#{startDate},#{endDate},#{name},#{description},#{createdName},#{createdAccount},#{createdAt},
                #{updatedName},#{updatedAccount},#{updatedAt})
            """)
    int insertRemark(RemarkRow row);

    @Select("SELECT LAST_INSERT_ID()")
    long insertedRemarkId();

    @Update("""
            UPDATE nx_daily_report_remark SET start_date=#{startDate},end_date=#{endDate},name=#{name},
                description=#{description},version=#{version},updated_name=#{updatedName},
                updated_account=#{updatedAccount},updated_at=#{updatedAt}
             WHERE id=#{id}
            """)
    int updateRemark(RemarkRow row);

    @Delete("DELETE FROM nx_daily_report_remark WHERE id=#{id}")
    int deleteRemark(long id);

    @Select("SELECT statistics_start FROM nx_daily_report_snapshot WHERE as_of=#{asOf}")
    LocalDate snapshotStart(LocalDateTime asOf);

    @Insert("""
            INSERT INTO nx_daily_report_export(export_no,from_date,to_date,as_of,row_count,reason,
                admin_id,operator_name,operator_account,recorded_at)
            VALUES(#{exportNo},#{from},#{to},#{asOf},#{rowCount},#{reason},#{adminId},#{name},#{account},#{recordedAt})
            """)
    int insertExport(ExportRow row);

    record RemarkRow(long id, long version, LocalDate startDate, LocalDate endDate, String name, String description,
                     String createdName, String createdAccount, LocalDateTime createdAt,
                     String updatedName, String updatedAccount, LocalDateTime updatedAt) {}

    record ExportRow(String exportNo, LocalDate from, LocalDate to, LocalDateTime asOf, int rowCount, String reason,
                     long adminId, String name, String account, LocalDateTime recordedAt) {}
}
