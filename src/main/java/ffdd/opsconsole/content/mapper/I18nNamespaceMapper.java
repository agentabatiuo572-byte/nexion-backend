package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.I18nNamespaceEntity;
import java.util.List;
import org.apache.ibatis.annotations.Select;

public interface I18nNamespaceMapper extends BaseMapper<I18nNamespaceEntity> {
    record MetadataRow(String rowKind, String code, String label, String details,
                       Integer issueCount, String status, Integer sortOrder) {}

    @Select("""
            SELECT 'namespace' AS rowKind, namespace_code AS code, variants AS label, last_change AS details,
                   NULL AS issueCount, NULL AS status, sort_order AS sortOrder
              FROM nx_i18n_namespace WHERE is_deleted = 0 AND status = 1
            UNION ALL
            SELECT 'issue', issue_code, issue_kind, samples_text, issue_count, status, sort_order
              FROM nx_i18n_integrity_issue WHERE is_deleted = 0
            UNION ALL
            SELECT 'finding', location, raw_copy, suggested_key, NULL, status, sort_order
              FROM nx_i18n_hardcoded_finding WHERE is_deleted = 0
             ORDER BY rowKind, sortOrder, code
            """)
    List<MetadataRow> overviewMetadata();
}
