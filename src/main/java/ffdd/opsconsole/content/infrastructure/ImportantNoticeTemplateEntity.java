package ffdd.opsconsole.content.infrastructure;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("nx_important_notice_template")
public class ImportantNoticeTemplateEntity {
    @TableId(type = IdType.INPUT)
    private String eventKey;
    private String category;
    private boolean enabled;
    private String contentJson;
    private String targetType;
    private String imTool;
    private String imLink;
    private String pageRoute;
    private int validDays;
    private long version;
    private LocalDateTime enabledAt;
    private Long updatedBy;
    @TableField(exist = false)
    private String updatedByName;
    @TableField(exist = false)
    private String updatedByUsername;
    private LocalDateTime updatedAt;
}
