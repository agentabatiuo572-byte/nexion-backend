package ffdd.opsconsole.team.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface AmbassadorMaterialMapper {
    String APPLICATION = "SELECT id,user_id userId,UPPER(status) status,application_reason bucket,event_date eventDate,"
            + "requested_budget_usdt budget,source_environment sourceEnvironment,run_id runId FROM nx_team_ambassador_application WHERE id=#{id} AND is_deleted=0";
    @Select(APPLICATION) Application application(long id);
    @Select(APPLICATION + " FOR UPDATE") Application lockApplication(long id);
    @Select("SELECT sandbox FROM nx_user WHERE id=#{id} AND status='ACTIVE' AND is_deleted=0") Integer userSandbox(long id);
    @Select("SELECT revision,bucket,budget_usdt budget,statement,attachments_json attachmentsJson FROM nx_team_ambassador_material_revision WHERE application_id=#{id} ORDER BY revision DESC LIMIT 1")
    Revision current(long id);
    @Insert("INSERT INTO nx_team_ambassador_material_revision(application_id,revision,bucket,budget_usdt,statement,attachments_json) VALUES(#{id},#{revision},#{bucket},#{budget},#{statement},#{attachmentsJson})")
    int insertRevision(@Param("id") long id,@Param("revision") long revision,@Param("bucket") String bucket,@Param("budget") BigDecimal budget,@Param("statement") String statement,@Param("attachmentsJson") String attachmentsJson);
    @Update("UPDATE nx_team_ambassador_application SET application_reason=#{bucket},requested_budget_usdt=#{budget},updated_at=NOW() WHERE id=#{id} AND UPPER(status)='PENDING' AND is_deleted=0")
    int updateApplication(@Param("id") long id,@Param("bucket") String bucket,@Param("budget") BigDecimal budget);
    @Insert("INSERT INTO nx_team_ambassador_material_file(file_id,application_id,user_id,kind,name,content_type,size_bytes,object_key) VALUES(#{fileId},#{applicationId},#{userId},#{kind},#{name},#{contentType},#{sizeBytes},#{objectKey})")
    int insertFile(FileRow row);
    @Select("SELECT file_id fileId,application_id applicationId,user_id userId,kind,name,content_type contentType,size_bytes sizeBytes,object_key objectKey FROM nx_team_ambassador_material_file WHERE file_id=#{fileId} AND application_id=#{applicationId}")
    FileRow file(@Param("applicationId") long applicationId,@Param("fileId") String fileId);
    @Select("SELECT revision,stage,status,reviewer_id reviewerId,reviewer_label reviewerLabel,reviewed_at reviewedAt,reason,verified_attendees verifiedAttendees,recognized_budget_usdt recognizedBudgetUsdt,missing_kinds_json missingKindsJson,idempotency_key idempotencyKey FROM nx_team_ambassador_material_review WHERE application_id=#{id} ORDER BY id DESC")
    List<Review> reviews(long id);

    // Admin lists only. The service checks F4 read authority before loading any material.
    @Select("""
            <script>
            SELECT a.id, a.user_id AS userId, UPPER(a.status) AS status, a.application_reason AS bucket,
                   a.event_date AS eventDate, a.requested_budget_usdt AS budget,
                   r.revision, r.bucket AS revisionBucket, r.budget_usdt AS revisionBudget,
                   r.statement, r.attachments_json AS attachmentsJson
              FROM nx_team_ambassador_application a
              LEFT JOIN nx_team_ambassador_material_revision r
                ON r.application_id = a.id AND r.revision = (
                    SELECT MAX(m.revision) FROM nx_team_ambassador_material_revision m WHERE m.application_id = a.id)
             WHERE a.is_deleted = 0 AND a.id IN
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<CurrentMaterial> currentMaterials(@Param("ids") List<Long> ids);

    @Select("""
            <script>
            SELECT application_id AS applicationId, revision, stage, status, reviewer_id AS reviewerId,
                   reviewer_label AS reviewerLabel, reviewed_at AS reviewedAt, reason,
                   verified_attendees AS verifiedAttendees, recognized_budget_usdt AS recognizedBudgetUsdt,
                   missing_kinds_json AS missingKindsJson, idempotency_key AS idempotencyKey
              FROM nx_team_ambassador_material_review
             WHERE application_id IN
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
             ORDER BY application_id, id DESC
            </script>
            """)
    List<MaterialReview> materialReviews(@Param("ids") List<Long> ids);

    @Select("""
            <script>
            SELECT file_id AS fileId, application_id AS applicationId, user_id AS userId, kind, name,
                   content_type AS contentType, size_bytes AS sizeBytes, NULL AS objectKey
              FROM nx_team_ambassador_material_file
             WHERE (application_id, file_id) IN
             <foreach collection="refs" item="ref" open="(" separator="," close=")">
               (#{ref.applicationId}, #{ref.fileId})
             </foreach>
            </script>
            """)
    List<FileRow> materialFiles(@Param("refs") List<FileRef> refs);

    record FileRef(long applicationId, String fileId) {
        public FileRef {
            // Match the file_id column's case-sensitive ascii_bin PAD SPACE comparison.
            if (fileId != null) fileId = fileId.replaceFirst(" +\\z", "");
        }
    }
    record CurrentMaterial(long id, long userId, String status, String bucket, LocalDate eventDate, BigDecimal budget,
                           Long revision, String revisionBucket, BigDecimal revisionBudget,
                           String statement, String attachmentsJson) {
        public Application application() {
            return new Application(id, userId, status, bucket, eventDate, budget, null, null);
        }

        public Revision current() {
            return revision == null ? null : new Revision(revision, revisionBucket, revisionBudget, statement, attachmentsJson);
        }
    }

    record MaterialReview(long applicationId, long revision, String stage, String status, long reviewerId,
                          String reviewerLabel, LocalDateTime reviewedAt, String reason, Integer verifiedAttendees,
                          BigDecimal recognizedBudgetUsdt, String missingKindsJson, String idempotencyKey) {
        public Review review() {
            return new Review(revision, stage, status, reviewerId, reviewerLabel, reviewedAt, reason, verifiedAttendees,
                    recognizedBudgetUsdt, missingKindsJson, idempotencyKey);
        }
    }

    @Insert("INSERT INTO nx_team_ambassador_material_review(application_id,revision,stage,status,reviewer_id,reviewer_label,reason,verified_attendees,recognized_budget_usdt,missing_kinds_json,idempotency_key) VALUES(#{id},#{revision},#{stage},#{status},#{reviewerId},#{reviewerLabel},#{reason},#{verifiedAttendees},#{recognizedBudgetUsdt},#{missingKindsJson},#{idempotencyKey})")
    int insertReview(@Param("id") long id,@Param("revision") long revision,@Param("stage") String stage,@Param("status") String status,@Param("reviewerId") long reviewerId,@Param("reviewerLabel") String reviewerLabel,@Param("reason") String reason,@Param("verifiedAttendees") Integer verifiedAttendees,@Param("recognizedBudgetUsdt") BigDecimal recognizedBudgetUsdt,@Param("missingKindsJson") String missingKindsJson,@Param("idempotencyKey") String idempotencyKey);
    record Application(long id,long userId,String status,String bucket,LocalDate eventDate,BigDecimal budget,String sourceEnvironment,String runId) {}
    record Revision(long revision,String bucket,BigDecimal budget,String statement,String attachmentsJson) {}
    record FileRow(String fileId,long applicationId,long userId,String kind,String name,String contentType,long sizeBytes,String objectKey) {}
    record Review(long revision,String stage,String status,long reviewerId,String reviewerLabel,LocalDateTime reviewedAt,String reason,Integer verifiedAttendees,BigDecimal recognizedBudgetUsdt,String missingKindsJson,String idempotencyKey) {}
}
