package ffdd.opsconsole.platform.domain;

import java.time.LocalDateTime;
import java.util.List;

/** Read-only source for every active server-owned platform configuration item. */
public interface PlatformParamRegistrySource {
    List<PlatformConfigItem> findAllActive();

    boolean channelDirectoryMoved();

    List<ChannelParameter> findChannelParameters();

    record ChannelParameter(String configKey, String configValue, String valueType, String source,
                            LocalDateTime updatedAt) {}
}
