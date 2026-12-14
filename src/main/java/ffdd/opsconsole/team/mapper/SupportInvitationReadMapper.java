package ffdd.opsconsole.team.mapper;

import ffdd.opsconsole.team.facade.SupportInvitationReadFacade.Invitee;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
// Fixed-scope ordinary relationship SELECTs only; no entity or generic CRUD surface.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface SupportInvitationReadMapper {
    @Select("""
        <script>
        SELECT id customerId,sponsor_user_id sponsorCustomerId,sandbox,is_deleted deleted,status
          FROM nx_user
         WHERE id IN
         <foreach collection="customerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
         ORDER BY id
        </script>
        """)
    List<Row> readUsers(@Param("customerIds") Collection<Long> customerIds);

    @Select("""
        <script>
        SELECT id customerId,sponsor_user_id sponsorCustomerId,sandbox,is_deleted deleted,status
          FROM nx_user
         WHERE sponsor_user_id IN
         <foreach collection="sponsorCustomerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
         ORDER BY sponsor_user_id,id
        </script>
        """)
    List<Row> children(@Param("sponsorCustomerIds") Collection<Long> sponsorCustomerIds);

    @Select("""
        <script>
        SELECT id AS customerId, CONCAT('U', LPAD(id, GREATEST(8, LENGTH(CAST(id AS CHAR))), '0')) AS userNo,
               nickname, #{depth} AS layer, created_at AS registeredAt, status
          FROM nx_user
         WHERE is_deleted = 0 AND id IN
         <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
         ORDER BY created_at DESC, userNo ASC
         LIMIT #{limit} OFFSET #{offset}
        </script>
        """)
    List<Invitee> invitees(@Param("ids") List<Long> ids, @Param("depth") int depth,
                           @Param("offset") long offset, @Param("limit") int limit);

    record Row(Long customerId, Long sponsorCustomerId, Integer sandbox, Integer deleted, String status) { }
}
