package ffdd.opsconsole.device.domain;

import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.device.dto.DeviceOpsQueryRequest;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface DeviceOpsRepository {
    Map<String, Object> overviewCounters();

    default Map<String, Object> overviewCounters(ReadScope scope) {
        if (scope != null) throw new UnsupportedOperationException("Scoped device overview is unavailable");
        return overviewCounters();
    }

    /** Durable device operator events, latest 50 within the last 24 hours. */
    default Map<String, Object> e5Observability() {
        return Map.of();
    }

    default Map<String, Object> e5Observability(ReadScope scope) {
        if (scope != null) throw new UnsupportedOperationException("Scoped device activity is unavailable");
        return e5Observability();
    }

    PageResult<DeviceOpsView> pageDevices(DeviceOpsQueryRequest request, boolean phones);

    default PageResult<DeviceOpsView> pageDevices(DeviceOpsQueryRequest request, boolean phones, ReadScope scope) {
        if (scope != null) throw new UnsupportedOperationException("Scoped devices are unavailable");
        return pageDevices(request, phones);
    }

    Set<Long> legacyPendingDeviceIds(List<Long> deviceIds);

    PageResult<DeviceOpsView> pageUserDevices(Long userId, long page, long size);

    List<DeviceOpsView> listUserDevices(Long userId, int limit);

    Optional<DeviceOpsView> findDevice(Long deviceId);

    Optional<DeviceOpsView> restoreDevice(DeviceOpsView device, LocalDateTime restoredAt);

    default Optional<E5RestoreState> e5RestoreState(Long deviceId, boolean lock) {
        return Optional.empty();
    }

    record E5RestoreState(Long deviceId, Long userId, String userNo, String instanceNo, String name,
                          String beforeStatus, String ownershipStatus, String beforePauseReason,
                          boolean opsPaused, String opsPauseReason, String afterStatus, String afterPauseReason,
                          boolean activated, boolean hardware, boolean restorable) { }

    /** FALSE/empty when the row is missing; the caller decides the refusal. */
    default Optional<String> ownershipStatus(Long deviceId) {
        return Optional.empty();
    }

    default long countActiveDevicesByUser(Long userId) {
        return 0;
    }

    /** Every activated device plus order, promotion and trial reservations; called with the owner lock held. */
    long countOccupiedSlotsForE5Activation(Long userId);

    boolean deviceHasPendingReplacement(Long userId, Long deviceId);

    boolean restoreOccupiesProductionSlot(Long deviceId);

    /** Serializes E5 activations for one owner before capacity is read. */
    default boolean lockUserForE5Activation(Long userId) {
        return false;
    }

    default Optional<DeviceOpsView> activateDevice(Long deviceId, LocalDateTime activatedAt) {
        return Optional.empty();
    }

    /** Writer target status for a force activation; adapter computes the same CASE as activateE5Device. */
    default String e5ActivationTargetStatus(Long deviceId) {
        return null;
    }

    default Optional<DeviceOpsView> deactivateE5Device(Long deviceId, boolean unbind, LocalDateTime now) {
        return Optional.empty();
    }

    default List<Long> lockE5BatchCandidateIds(Long userId, boolean pause, int limit) {
        return List.of();
    }

    default int pauseDevicesByUser(Long userId, String reason, LocalDateTime now) {
        return 0;
    }

    default int resumeDevicesByUser(Long userId, List<Long> deviceIds, LocalDateTime now) {
        return 0;
    }

    void syncSimulatedPause(Long userId, List<Long> deviceIds, boolean pause, LocalDateTime now);

    DeviceTradeinOverviewView e3TradeinOverview(LocalDateTime since, LocalDateTime monthStart, int earlyEnd, int midEnd);

    Optional<DeviceOpsView> executeTradeinAction(String operation, Long deviceId, String tradeInNo, LocalDateTime now);

    Map<String, String> e3Config();

    void upsertE3Config(String key, String value, String valueType, String operator);

}
