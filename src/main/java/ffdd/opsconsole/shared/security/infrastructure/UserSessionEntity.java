package ffdd.opsconsole.shared.security.infrastructure;

import com.baomidou.mybatisplus.annotation.TableName;
import ffdd.opsconsole.shared.domain.BaseEntity;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("nx_user_session")
public class UserSessionEntity extends BaseEntity {
    private Long userId;
    private String refreshTokenId;
    private String deviceName;
    private String clientIp;
    private LocalDateTime expiresAt;
    private LocalDateTime revokedAt;
    private LocalDateTime lastActiveAt;
    private LocalDateTime recentOnlineAt;
    private String clientPlatform;
    private String sessionChainId;
    private String rotatedToId;
    private LocalDateTime rotationRedeemedAt;
    private String sessionGroup;
    private String installationId;
    private Long appSessionVersion;
    private Boolean executionSupported;
    private String loginAttemptId;
    private String sessionEndedReason;
}
