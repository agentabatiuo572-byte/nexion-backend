package ffdd.opsconsole.content.infrastructure;

import com.baomidou.mybatisplus.annotation.TableName;
import ffdd.opsconsole.shared.domain.BaseEntity;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("nx_disclosure_draft")
public class DisclosureDraftEntity extends BaseEntity {
    private String jurisdictionCode;
    private String versionLabel;
    private String languageScope;
    private String effectiveDate;
    private Boolean requiresReack;
    private String zhBody;
    private String viBody;
    private String enBody;
    private String translationsJson;
    private String status;
    private Long revision;
    private String contentHash;
    private String lastOperator;
    private LocalDateTime publishedAt;
}
