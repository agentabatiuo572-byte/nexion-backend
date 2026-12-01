package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.DisclosureJurisdictionEntity;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface DisclosureJurisdictionMapper extends BaseMapper<DisclosureJurisdictionEntity> {
    @Select("""
            SELECT j.jurisdiction_code, j.jurisdiction_name, j.country_codes, j.version_label, j.status,
                   DATE_FORMAT(d.published_at, '%Y-%m-%d %H:%i:%s') AS published_at_label
              FROM nx_disclosure_jurisdiction j
              LEFT JOIN nx_disclosure_draft d
                ON d.jurisdiction_code = j.jurisdiction_code AND d.version_label = j.version_label
               AND d.is_deleted = 0 AND d.status IN ('PUBLISHED', 'SUPERSEDED')
             WHERE j.is_deleted = 0
             ORDER BY j.id
            """)
    List<DisclosureJurisdictionEntity> selectWithPublicationTimes();

    @Select("""
            SELECT * FROM nx_disclosure_jurisdiction
             WHERE jurisdiction_code = UPPER(#{jurisdiction}) AND is_deleted = 0
             LIMIT 1 FOR UPDATE
            """)
    DisclosureJurisdictionEntity selectForUpdate(@Param("jurisdiction") String jurisdiction);
}
