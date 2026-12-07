package ffdd.opsconsole.shared.customer.mapper;

import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CustomerPhoneMapper {
    @Select("""
            <script>
            SELECT id, nickname, country_code AS countryCode, phone, COALESCE(sandbox, 0) AS sandbox
              FROM nx_user
             WHERE is_deleted = 0 AND id IN
               <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<Customer> customers(@Param("ids") Collection<Long> ids);

    record Customer(Long id, String nickname, String countryCode, String phone, boolean sandbox) {}
}
