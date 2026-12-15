package ffdd.opsconsole.content.infrastructure;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("nx_important_notice")
public class ImportantNoticeEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String noticeNo;
    private long userId;
    private String eventKey;
    private long sourceId;
    private String sourceKey;
    private String dedupKey;
    private String status;
    private LocalDateTime occurredAt;
    private LocalDateTime expiresAt;
}
