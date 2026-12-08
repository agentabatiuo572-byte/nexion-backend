package ffdd.opsconsole.content.businessnotification;

import ffdd.opsconsole.content.businessnotification.mapper.BusinessNotificationMapper;
import ffdd.opsconsole.content.push.EarningPushService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Projects committed facts only. Notification retries never touch financial or device state. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name="nexion.business-notifications.enabled",havingValue="true")
public class BusinessNotificationService {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(BusinessNotificationService.class);
    private final BusinessNotificationMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private EarningPushService earningPush;

    @Scheduled(fixedDelayString="${nexion.business-notifications.delay-ms:30000}")
    // INSERT ... SELECT must read business sources without retaining shared locks until the scan commits.
    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public void scan() {
        if (mapper.lockControl()==null) throw new IllegalStateException("BUSINESS_NOTIFICATION_MIGRATION_REQUIRED");
        repairWithdrawals(null);
        mapper.seedDevices();
        // UPDATE JOIN would still retain source device/runtime locks at READ_COMMITTED.
        // The control row serializes state-only writes; alert reads recheck current business facts.
        mapper.recoveredDeviceIds().forEach(mapper::resetRecoveredDevice);
        mapper.abnormalDevices().forEach(device->mapper.startAbnormalDevice(device.deviceId(),device.userId()));
        mapper.facts().forEach(this::emit);
        mapper.earningFacts(ffdd.opsconsole.shared.config.StorageTime.offset().getId()).forEach(this::emit);
        mapper.withdrawalFacts(null,false).forEach(this::emit);
        mapper.trialDeadlines().forEach(this::emit);
        for (var fact : mapper.deviceAlerts()) {
            emit(fact);
            mapper.markDeviceAlert(fact.factKey());
        }
    }

    /**
     * B79: committed earnings.credited events project immediately from this account's own credit
     * rows; the scan stays as the backfill path and both share the fact key.
     */
    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public int emitEarning(String receiptNo, Long userId) {
        if (receiptNo==null || receiptNo.isBlank() || userId==null || userId<=0) return 0;
        if (mapper.earningCutover()==null) return 0;
        var facts=mapper.earningFact(receiptNo.trim(),userId,ffdd.opsconsole.shared.config.StorageTime.offset().getId());
        int written=0;
        for (var fact:facts) written+=emit(fact);
        return written;
    }

    /** Account-scoped station recovery; it never inserts an outbox event or a native delivery. */
    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public void collectWithdrawalAttention(Long userId) {
        if(userId==null || userId<=0) throw new IllegalArgumentException("NOTIFICATION_RECIPIENT_INVALID");
        if(mapper.control()==null) throw new IllegalStateException("BUSINESS_NOTIFICATION_MIGRATION_REQUIRED");
        repairWithdrawals(userId);
        mapper.withdrawalFacts(userId,true).forEach(fact->emit(fact,true));
        mapper.withdrawalStateFacts(userId).forEach(fact->emit(fact,true));
    }

    private void repairWithdrawals(Long userId) {
        for(var repair:mapper.withdrawalRepairs(userId)) {
            mapper.repairWithdrawalNotification(repair);
            mapper.repairWithdrawalActionRoute(repair);
        }
    }

    int emit(BusinessNotificationFact fact) {
        return emit(fact,false);
    }

    /** Returns 1 only when a brand-new station row was really written for this fact. */
    private int emit(BusinessNotificationFact fact,boolean stationOnly) {
        if (fact.userId()==null || fact.userId()<=0) throw new IllegalArgumentException("NOTIFICATION_RECIPIENT_INVALID");
        LocalizedCopy copy = copy(fact.messageKey());
        String existing = "deposit".equals(fact.messageKey()) ? mapper.existingTopup(fact.factKey(),fact.userId()) : null;
        if("payment_method".equals(fact.messageKey())) existing=mapper.existingPaymentMethod(fact.factKey(),fact.userId());
        String bizNo = existing==null ? (stationOnly ? "STATION1:"+bizNo(fact.factKey()).substring(8) : bizNo(fact.factKey())) : existing;
        if (mapper.receipt(fact.factKey(),bizNo,fact.userId())==0) return 0;
        if (!"earning_credited".equals(fact.messageKey())) {
            // Existing kinds keep their fact row and their upsert semantics (0 or 2 both mean the
            // notification they already created still stands).
            return mapper.notify(fact,bizNo,copy.zh(),copy.en(),copy.vi())>0?1:0;
        }
        // A plain INSERT makes the first write distinguishable: 1 is a brand-new station row.
        // 0 rows means the row was already there or the recipient is gone, so only this run's
        // fact receipt is removed; an INSERT failure rolls the whole emitEarning transaction back
        // and leaves neither the receipt nor a station row.
        if (mapper.notifyEarning(fact,bizNo,copy.zh(),copy.en(),copy.vi())!=1) {
            mapper.dropReceipt(fact.factKey(),fact.userId());
            return 0;
        }
        if (earningPush != null) {
            String receipt = fact.factKey().startsWith("EARNING:") ? fact.factKey().substring(8) : null;
            Runnable push = () -> {
                try {
                    earningPush.onStationFirstWrite(fact.userId(), receipt);
                } catch (RuntimeException failure) {
                    LOG.warn("Earning native push generation failed user={} type={}", fact.userId(), failure.getClass().getSimpleName());
                }
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { push.run(); }
                });
            } else {
                push.run();
            }
        }
        return 1;
    }

    static String bizNo(String key) {
        try { return "NATIVE1:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(key.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    record Text(String zh, String en, String vi) {
        String localized(String language) {
            return switch (language) {
                case "zh" -> zh;
                case "vi" -> vi;
                default -> en;
            };
        }
    }

    record LocalizedCopy(String zh, String en, String vi, Text title, Text body) {
        LocalizedCopy(Text title, Text body) {
            this(fallback(title.zh(), body.zh()), fallback(title.en(), body.en()), fallback(title.vi(), body.vi()), title, body);
        }

        private static String fallback(String title, String body) {
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("title", title).put("body", body).toString();
        }
    }

    public record StationCopy(String title, String body, String details) {}

    public static StationCopy stationFallback(String key, String language) {
        LocalizedCopy copy = copy(key);
        return new StationCopy(copy.title().localized(language), copy.body().localized(language),
                new Text("查看详情", "View details", "Xem chi tiết").localized(language));
    }

    static Text text(String key) {
        return copy(key).body();
    }

    static LocalizedCopy copy(String key) {
        LocalizedCopy copy = COPY.get(key);
        if (copy == null) throw new IllegalArgumentException("UNKNOWN_BUSINESS_NOTIFICATION_MESSAGE");
        return copy;
    }

    private static final Map<String, LocalizedCopy> COPY = Map.ofEntries(
        Map.entry("purchase_delivered", new LocalizedCopy(
                new Text("设备购买成功", "Device purchase complete", "Mua thiết bị thành công"),
                new Text("付款已确认，设备已激活或放入设备仓库。", "Payment confirmed, and your device is active or in inventory.", "Đã xác nhận thanh toán, thiết bị đã kích hoạt hoặc vào kho."))),
        Map.entry("purchase_timeout", new LocalizedCopy(
                new Text("订单已取消", "Order cancelled", "Đơn hàng đã hủy"),
                new Text("付款已超时；如已付款，请勿重复付款。", "Payment timed out; if you already paid, do not pay again.", "Đã hết thời gian thanh toán; nếu bạn đã thanh toán, vui lòng không thanh toán lại."))),
        Map.entry("purchase_review", new LocalizedCopy(
                new Text("付款正在确认中", "Confirming your payment", "Đang xác nhận thanh toán"),
                new Text("客服会协助处理，请勿再次付款。", "Support will help; please do not pay again.", "Bộ phận hỗ trợ sẽ giúp bạn, vui lòng không thanh toán lại."))),
        Map.entry("deposit", new LocalizedCopy(
                new Text("充值已到账", "Deposit credited", "Tiền nạp đã được ghi có"),
                new Text("到账金额已记入账单流水。", "The amount is recorded in Bills.", "Số tiền đã ghi vào Sao kê."))),
        Map.entry("withdrawal_completed", new LocalizedCopy(
                new Text("提现已完成", "Withdrawal complete", "Rút tiền đã hoàn tất"),
                new Text("请在你的收款账户核对这笔款项。", "Check that it arrived in your receiving account.", "Vui lòng kiểm tra tài khoản nhận tiền của bạn."))),
        Map.entry("withdrawal_returned", new LocalizedCopy(
                new Text("提现未完成", "Withdrawal not completed", "Rút tiền chưa hoàn tất"),
                new Text("提现金额已退回你的钱包。", "Funds are back in your wallet.", "Tiền đã hoàn về ví."))),
        Map.entry("withdrawal_failed", new LocalizedCopy(
                new Text("提现失败", "Withdrawal failed", "Rút tiền không thành công"),
                new Text("请联系客服处理这笔提现。", "Contact support to resolve it.", "Liên hệ hỗ trợ để xử lý."))),
        Map.entry("withdrawal_rejected", new LocalizedCopy(
                new Text("提现未通过", "Withdrawal declined", "Rút tiền bị từ chối"),
                new Text("提现金额已退回钱包，如有疑问请联系客服。", "The amount is back in your wallet; contact support with any questions.", "Số tiền đã được hoàn về ví; nếu có thắc mắc, vui lòng liên hệ hỗ trợ."))),
        Map.entry("withdrawal_frozen", new LocalizedCopy(
                new Text("提现已暂停", "Withdrawal paused", "Lệnh rút đang tạm dừng"),
                new Text("款项暂不可用，请联系客服。", "The funds are temporarily unavailable; please contact support.", "Khoản tiền tạm thời chưa khả dụng, vui lòng liên hệ hỗ trợ."))),
        Map.entry("withdrawal_delayed", new LocalizedCopy(
                new Text("提现处理已延后", "Withdrawal delayed", "Lệnh rút bị tạm hoãn"),
                new Text("安全确认完成前暂不打款，请勿重复提现。", "Payout is on hold until the safety check is done; do not withdraw again.", "Chưa chi trả cho đến khi kiểm tra an toàn xong, vui lòng không rút lại."))),
        Map.entry("withdrawal_review_required", new LocalizedCopy(
                new Text("提现正在安全确认", "Verifying your withdrawal", "Đang kiểm tra an toàn lệnh rút"),
                new Text("确认完成前暂不打款，请勿重复提现。", "Payout is on hold until verification is complete; do not withdraw again.", "Chưa chi trả cho đến khi kiểm tra xong, vui lòng không rút lại."))),
        Map.entry("withdrawal_state", new LocalizedCopy(
                new Text("提现需要关注", "Withdrawal needs attention", "Lệnh rút cần chú ý"),
                new Text("这笔提现未成功或仍在处理，原因见提现状态，需要时请联系客服。", "It failed or is still in progress; see its status and reason, or contact support.", "Lệnh rút chưa thành công hoặc đang xử lý; xem trạng thái, lý do hoặc liên hệ hỗ trợ."))),
        Map.entry("refund", new LocalizedCopy(
                new Text("订单退款已完成", "Order refund complete", "Hoàn tiền đơn hàng đã hoàn tất"),
                new Text("退款金额可在账单流水核对。", "Check the refunded amount in Bills.", "Kiểm tra số tiền hoàn trong Sao kê."))),
        Map.entry("password", new LocalizedCopy(
                new Text("登录密码已更新", "Sign-in password updated", "Mật khẩu đăng nhập đã được cập nhật"),
                new Text("如非本人操作，请立即修改密码并退出其他设备。", "If this wasn't you, change your password and sign out other devices now.", "Nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay."))),
        Map.entry("payment_method", new LocalizedCopy(
                new Text("收付款信息已变更", "Payment details changed", "Thông tin thanh toán đã thay đổi"),
                new Text("如非本人操作，请立即修改密码并退出其他设备。", "If this wasn't you, change your password and sign out other devices now.", "Nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay."))),
        Map.entry("security", new LocalizedCopy(
                new Text("账号安全状态已变更", "Account security changed", "Bảo mật tài khoản đã thay đổi"),
                new Text("请在安全设置中核对，如有疑问请联系客服。", "Review it in Security; contact support with any questions.", "Hãy kiểm tra trong mục Bảo mật; nếu có thắc mắc, vui lòng liên hệ hỗ trợ."))),
        Map.entry("new_signin", new LocalizedCopy(
                new Text("账号有新的登录", "New sign-in to your account", "Tài khoản có lượt đăng nhập mới"),
                new Text("你的账号在新的设备或网络上登录，如非本人操作，请立即修改密码并退出其他设备。", "There was a sign-in to your account from a new device or network; if this wasn't you, change your password and sign out other devices now.", "Tài khoản của bạn vừa đăng nhập trên thiết bị hoặc mạng mới; nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay."))),
        Map.entry("support", new LocalizedCopy(
                new Text("客服有新回复", "New reply from support", "Bộ phận hỗ trợ có phản hồi mới"),
                new Text("打开会话即可查看和回复。", "Open the chat to read and reply.", "Mở để xem và trả lời."))),
        Map.entry("device_alert", new LocalizedCopy(
                new Text("设备持续异常", "Persistent device issue", "Thiết bị gặp sự cố kéo dài"),
                new Text("设备离线或运行异常，长时间未恢复请联系客服。", "Your device is offline or not running normally; contact support if it doesn't recover.", "Thiết bị đang ngoại tuyến hoặc hoạt động bất thường; nếu lâu chưa khôi phục, vui lòng liên hệ hỗ trợ."))),
        Map.entry("earning_credited", new LocalizedCopy(
                new Text("收益已到账", "Earnings credited", "Thu nhập đã được ghi có"),
                new Text("这笔收益已记入收益凭证。", "Added to your Earnings receipts.", "Có trong Biên nhận thu nhập."))),
        Map.entry("trial_24h", new LocalizedCopy(
                new Text("设备试用 24 小时内结束", "Device trial ends in 24h", "Dùng thử thiết bị kết thúc trong 24 giờ"),
                new Text("已累计的试用收益可用于抵扣购机。", "Your trial earnings so far can go toward a device purchase.", "Thu nhập dùng thử đã tích lũy có thể dùng để khấu trừ khi mua máy."))),
        Map.entry("trial_1h", new LocalizedCopy(
                new Text("设备试用 1 小时内结束", "Device trial ends in 1h", "Dùng thử thiết bị kết thúc trong 1 giờ"),
                new Text("已累计的试用收益可用于抵扣购机。", "Your trial earnings so far can go toward a device purchase.", "Thu nhập dùng thử đã tích lũy có thể dùng để khấu trừ khi mua máy."))),
        Map.entry("trial_end", new LocalizedCopy(
                new Text("设备试用已到期", "Device trial expired", "Dùng thử thiết bị đã hết hạn"),
                new Text("试用收益仍可抵扣购机，请在过期前使用。", "Your trial earnings can still go toward a device purchase until they expire.", "Thu nhập dùng thử vẫn được khấu trừ khi mua máy cho đến khi hết hạn."))),
        Map.entry("retention_24h", new LocalizedCopy(
                new Text("试用收益 24 小时内过期", "Trial earnings expire in 24h", "Thu nhập dùng thử hết hạn trong 24 giờ"),
                new Text("过期后不能再用于抵扣购机。", "After that, they can't go toward a device purchase.", "Sau đó, khoản này không thể dùng để khấu trừ khi mua máy."))),
        Map.entry("retention_1h", new LocalizedCopy(
                new Text("试用收益 1 小时内过期", "Trial earnings expire in 1h", "Thu nhập dùng thử hết hạn trong 1 giờ"),
                new Text("过期后不能再用于抵扣购机。", "After that, they can't go toward a device purchase.", "Sau đó, khoản này không thể dùng để khấu trừ khi mua máy."))),
        Map.entry("retention_end", new LocalizedCopy(
                new Text("试用收益已过期", "Trial earnings expired", "Thu nhập dùng thử đã hết hạn"),
                new Text("已不能抵扣购机，可选购设备继续使用。", "They can no longer go toward a purchase; choose a device to continue.", "Không thể khấu trừ khi mua máy nữa; hãy chọn mua thiết bị để tiếp tục.")))
    );
}
