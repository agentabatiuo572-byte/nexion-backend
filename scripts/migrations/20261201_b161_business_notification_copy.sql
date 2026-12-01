-- Publish new title/body keys and carry forward operator edits to the old body copy.
SET NAMES utf8mb4;
CREATE TABLE IF NOT EXISTS nx_business_notification_copy_cutover (
  id TINYINT NOT NULL PRIMARY KEY,
  last_legacy_notification_id BIGINT NOT NULL
) ENGINE=InnoDB;

START TRANSACTION;
INSERT IGNORE INTO nx_business_notification_copy_cutover(id,last_legacy_notification_id)
SELECT 1,COALESCE(MAX(id),0) FROM nx_notification;
DROP TEMPORARY TABLE IF EXISTS b161_notification_copy;
CREATE TEMPORARY TABLE b161_notification_copy (
  fact_key VARCHAR(64) PRIMARY KEY,
  title_zh VARCHAR(1024), title_en VARCHAR(1024), title_vi VARCHAR(1024), title_other JSON,
  body_zh VARCHAR(1024), body_en VARCHAR(1024), body_vi VARCHAR(1024), body_other JSON,
  legacy_zh VARCHAR(1024), legacy_en VARCHAR(1024), legacy_vi VARCHAR(1024), legacy_other JSON
) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
INSERT INTO b161_notification_copy VALUES
  ('purchase_delivered','设备购买成功','Device purchase complete','Mua thiết bị thành công',NULL,'付款已确认，设备已激活或放入设备仓库。','Payment confirmed, and your device is active or in inventory.','Đã xác nhận thanh toán, thiết bị đã kích hoạt hoặc vào kho.',NULL,'付款成功，设备已开通，请查看订单。','Payment received and your device is ready. View your order.','Đã nhận thanh toán và thiết bị đã sẵn sàng. Xem đơn hàng.',NULL),
  ('purchase_timeout','订单已取消','Order cancelled','Đơn hàng đã hủy',NULL,'付款已超时；如已付款，请勿重复付款。','Payment timed out; if you already paid, do not pay again.','Đã hết thời gian thanh toán; nếu bạn đã thanh toán, vui lòng không thanh toán lại.',NULL,'付款超时，订单已取消。如已付款，请勿重复付款。','Payment timed out and your order was cancelled. If you already paid, do not pay again.','Thanh toán hết hạn, đơn hàng đã hủy. Nếu đã thanh toán, vui lòng không thanh toán lại.',NULL),
  ('purchase_review','付款正在确认中','Confirming your payment','Đang xác nhận thanh toán',NULL,'客服会协助处理，请勿再次付款。','Support will help; please do not pay again.','Bộ phận hỗ trợ sẽ giúp bạn, vui lòng không thanh toán lại.',NULL,'付款状态已更新，请查看订单处理进度。','Your payment status changed. View your order progress.','Trạng thái thanh toán đã thay đổi. Xem tiến độ đơn hàng.',NULL),
  ('deposit','充值已到账','Deposit credited','Tiền nạp đã được ghi có',NULL,'到账金额已记入账单流水。','The amount is recorded in Bills.','Số tiền đã ghi vào Sao kê.',NULL,'充值已到账，请查看钱包记录。','Your deposit has been credited. View your wallet history.','Tiền nạp đã được ghi có. Vui lòng xem lịch sử ví.',NULL),
  ('withdrawal_completed','提现已完成','Withdrawal complete','Rút tiền đã hoàn tất',NULL,'请在你的收款账户核对这笔款项。','Check that it arrived in your receiving account.','Vui lòng kiểm tra tài khoản nhận tiền của bạn.',NULL,'提现已完成，请查看该笔提现详情。','Your withdrawal is complete. View this withdrawal''s details.','Rút tiền đã hoàn tất. Xem chi tiết giao dịch rút tiền này.',NULL),
  ('withdrawal_returned','提现未完成','Withdrawal not completed','Rút tiền chưa hoàn tất',NULL,'提现金额已退回你的钱包。','Funds are back in your wallet.','Tiền đã hoàn về ví.',NULL,'提现未完成，资金已退回，请查看该笔提现详情。','Your withdrawal was not completed and funds were returned. View this withdrawal''s details.','Rút tiền chưa hoàn tất và tiền đã được hoàn lại. Xem chi tiết giao dịch này.',NULL),
  ('withdrawal_failed','提现失败','Withdrawal failed','Rút tiền không thành công',NULL,'请联系客服处理这笔提现。','Contact support to resolve it.','Liên hệ hỗ trợ để xử lý.',NULL,'提现失败，请查看该笔提现的状态、原因与处理指引。','Your withdrawal failed. View its status, reason and next steps.','Rút tiền không thành công. Xem trạng thái, lý do và hướng dẫn xử lý.',NULL),
  ('withdrawal_rejected','提现未通过','Withdrawal declined','Rút tiền bị từ chối',NULL,'提现金额已退回钱包，如有疑问请联系客服。','The amount is back in your wallet; contact support with any questions.','Số tiền đã được hoàn về ví; nếu có thắc mắc, vui lòng liên hệ hỗ trợ.',NULL,'提现审核未通过，请查看该笔提现详情。','Your withdrawal review was not approved. View this withdrawal''s details.','Yêu cầu rút tiền không được duyệt. Xem chi tiết giao dịch này.',NULL),
  ('withdrawal_frozen','提现已暂停','Withdrawal paused','Lệnh rút đang tạm dừng',NULL,'款项暂不可用，请联系客服。','The funds are temporarily unavailable; please contact support.','Khoản tiền tạm thời chưa khả dụng, vui lòng liên hệ hỗ trợ.',NULL,'提现已冻结，请查看该笔提现的状态与处理指引。','Your withdrawal was frozen. View its status and next steps.','Yêu cầu rút tiền đã bị đóng băng. Xem trạng thái và hướng dẫn xử lý.',NULL),
  ('withdrawal_delayed','提现处理已延后','Withdrawal delayed','Lệnh rút bị tạm hoãn',NULL,'安全确认完成前暂不打款，请勿重复提现。','Payout is on hold until the safety check is done; do not withdraw again.','Chưa chi trả cho đến khi kiểm tra an toàn xong, vui lòng không rút lại.',NULL,'提现处理已延后，请查看该笔提现详情。','Your withdrawal processing was delayed. View this withdrawal''s details.','Việc xử lý rút tiền đã bị hoãn. Xem chi tiết giao dịch này.',NULL),
  ('withdrawal_review_required','提现正在安全确认','Verifying your withdrawal','Đang kiểm tra an toàn lệnh rút',NULL,'确认完成前暂不打款，请勿重复提现。','Payout is on hold until verification is complete; do not withdraw again.','Chưa chi trả cho đến khi kiểm tra xong, vui lòng không rút lại.',NULL,'提现需要复核，请查看该笔提现的状态与处理指引。','Your withdrawal requires review. View its status and next steps.','Yêu cầu rút tiền cần được xem xét. Xem trạng thái và hướng dẫn xử lý.',NULL),
  ('withdrawal_state','提现需要关注','Withdrawal needs attention','Lệnh rút cần chú ý',NULL,'这笔提现未成功或仍在处理，原因见提现状态，需要时请联系客服。','It failed or is still in progress; see its status and reason, or contact support.','Lệnh rút chưa thành công hoặc đang xử lý; xem trạng thái, lý do hoặc liên hệ hỗ trợ.',NULL,'提现状态提醒：该笔提现失败或需要关注，请查看原单状态、原因与处理指引。','Withdrawal status reminder: this withdrawal failed or needs attention. View its current details and next steps.','Nhắc trạng thái rút tiền: giao dịch thất bại hoặc cần chú ý. Xem chi tiết hiện tại và hướng dẫn xử lý.',NULL),
  ('refund','订单退款已完成','Order refund complete','Hoàn tiền đơn hàng đã hoàn tất',NULL,'退款金额可在账单流水核对。','Check the refunded amount in Bills.','Kiểm tra số tiền hoàn trong Sao kê.',NULL,'订单退款已完成，请查看钱包记录。','Your order refund is complete. View your wallet history.','Hoàn tiền đơn hàng đã hoàn tất. Vui lòng xem lịch sử ví.',NULL),
  ('password','登录密码已更新','Sign-in password updated','Mật khẩu đăng nhập đã được cập nhật',NULL,'如非本人操作，请立即修改密码并退出其他设备。','If this wasn''t you, change your password and sign out other devices now.','Nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay.',NULL,'您的登录密码已更新。如非本人操作，请及时检查账号安全。','Your sign-in password was updated. Review account security if this was not you.','Mật khẩu đăng nhập đã được cập nhật. Kiểm tra bảo mật nếu không phải bạn thực hiện.',NULL),
  ('payment_method','收付款信息已变更','Payment details changed','Thông tin thanh toán đã thay đổi',NULL,'如非本人操作，请立即修改密码并退出其他设备。','If this wasn''t you, change your password and sign out other devices now.','Nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay.',NULL,'您的收付款信息已变更。如非本人操作，请及时检查账号安全。','Your payment details changed. Review account security if this was not you.','Thông tin thanh toán đã thay đổi. Kiểm tra bảo mật nếu không phải bạn thực hiện.',NULL),
  ('security','账号安全状态已变更','Account security changed','Bảo mật tài khoản đã thay đổi',JSON_OBJECT('id','Keamanan akun berubah','ms','Keselamatan akaun berubah','fil','Nagbago ang seguridad ng account','ru','Безопасность аккаунта изменена','kk','Аккаунт қауіпсіздігі өзгерді','uz','Hisob xavfsizligi oʻzgardi'),'请在安全设置中核对，如有疑问请联系客服。','Review it in Security; contact support with any questions.','Hãy kiểm tra trong mục Bảo mật; nếu có thắc mắc, vui lòng liên hệ hỗ trợ.',JSON_OBJECT('id','Periksa di menu Keamanan; hubungi dukungan jika ada pertanyaan.','ms','Semak dalam Keselamatan; hubungi sokongan jika ada pertanyaan.','fil','Suriin ito sa Seguridad; kontakin ang support kung may tanong.','ru','Проверьте в разделе «Безопасность»; с вопросами напишите в поддержку.','kk','«Қауіпсіздік» бөлімінен тексеріңіз; сұрақ болса, қолдау қызметіне жазыңыз.','uz','«Xavfsizlik» boʻlimida tekshiring; savollar boʻlsa, yordam xizmatiga yozing.'),'您的账号安全状态已变更，请查看详情。','Your account security status changed. View details.','Trạng thái bảo mật tài khoản đã thay đổi. Vui lòng xem chi tiết.',JSON_OBJECT('id','Status keamanan akun Anda telah berubah. Lihat detailnya.','ms','Status keselamatan akaun anda telah berubah. Lihat butirannya.','fil','Nagbago ang status ng seguridad ng iyong account. Tingnan ang mga detalye.','ru','Статус безопасности вашей учётной записи изменился. Посмотрите подробности.','kk','Аккаунтыңыздың қауіпсіздік күйі өзгерді. Толығырақ қараңыз.','uz','Hisobingiz xavfsizlik holati o‘zgardi. Tafsilotlarni ko‘ring.')),
  ('new_signin','账号有新的登录','New sign-in to your account','Tài khoản có lượt đăng nhập mới',NULL,'你的账号在新的设备或网络上登录，如非本人操作，请立即修改密码并退出其他设备。','There was a sign-in to your account from a new device or network; if this wasn''t you, change your password and sign out other devices now.','Tài khoản của bạn vừa đăng nhập trên thiết bị hoặc mạng mới; nếu không phải bạn, hãy đổi mật khẩu và đăng xuất các thiết bị khác ngay.',NULL,'您的账号出现新的登录环境，请检查账号安全。','A new sign-in environment was detected. Review account security.','Phát hiện môi trường đăng nhập mới. Vui lòng kiểm tra bảo mật tài khoản.',NULL),
  ('support','客服有新回复','New reply from support','Bộ phận hỗ trợ có phản hồi mới',NULL,'打开会话即可查看和回复。','Open the chat to read and reply.','Mở để xem và trả lời.',NULL,'客服有新回复，请打开会话查看。','Support sent a new reply. Open your conversation to view it.','Bộ phận hỗ trợ có phản hồi mới. Mở cuộc trò chuyện để xem.',NULL),
  ('device_alert','设备持续异常','Persistent device issue','Thiết bị gặp sự cố kéo dài',NULL,'设备离线或运行异常，长时间未恢复请联系客服。','Your device is offline or not running normally; contact support if it doesn''t recover.','Thiết bị đang ngoại tuyến hoặc hoạt động bất thường; nếu lâu chưa khôi phục, vui lòng liên hệ hỗ trợ.',NULL,'您的设备持续异常，请查看设备状态。','Your device has a persistent issue. Review its status.','Thiết bị đang gặp sự cố kéo dài. Vui lòng kiểm tra trạng thái.',NULL),
  ('earning_credited','收益已到账','Earnings credited','Thu nhập đã được ghi có',NULL,'这笔收益已记入收益凭证。','Added to your Earnings receipts.','Có trong Biên nhận thu nhập.',NULL,NULL,NULL,NULL,NULL),
  ('trial_24h','设备试用 24 小时内结束','Device trial ends in 24h','Dùng thử thiết bị kết thúc trong 24 giờ',NULL,'已累计的试用收益可用于抵扣购机。','Your trial earnings so far can go toward a device purchase.','Thu nhập dùng thử đã tích lũy có thể dùng để khấu trừ khi mua máy.',NULL,'设备试用将在24小时内结束，请查看试用详情。','Your device trial ends within 24 hours. View trial details.','Dùng thử thiết bị sẽ kết thúc trong 24 giờ. Vui lòng xem chi tiết.',NULL),
  ('trial_1h','设备试用 1 小时内结束','Device trial ends in 1h','Dùng thử thiết bị kết thúc trong 1 giờ',NULL,'已累计的试用收益可用于抵扣购机。','Your trial earnings so far can go toward a device purchase.','Thu nhập dùng thử đã tích lũy có thể dùng để khấu trừ khi mua máy.',NULL,'设备试用将在1小时内结束，请查看试用详情。','Your device trial ends within 1 hour. View trial details.','Dùng thử thiết bị sẽ kết thúc trong 1 giờ. Vui lòng xem chi tiết.',NULL),
  ('trial_end','设备试用已到期','Device trial expired','Dùng thử thiết bị đã hết hạn',NULL,'试用收益仍可抵扣购机，请在过期前使用。','Your trial earnings can still go toward a device purchase until they expire.','Thu nhập dùng thử vẫn được khấu trừ khi mua máy cho đến khi hết hạn.',NULL,'设备试用期已结束，请查看抵扣保留期详情。','Your device trial has ended. View the deduction retention details.','Thời gian dùng thử thiết bị đã kết thúc. Xem thời hạn giữ khấu trừ.',NULL),
  ('retention_24h','试用收益 24 小时内过期','Trial earnings expire in 24h','Thu nhập dùng thử hết hạn trong 24 giờ',NULL,'过期后不能再用于抵扣购机。','After that, they can''t go toward a device purchase.','Sau đó, khoản này không thể dùng để khấu trừ khi mua máy.',NULL,'试用抵扣保留期将在24小时内结束，请查看详情。','Your trial deduction retention ends within 24 hours. View details.','Thời hạn giữ khấu trừ dùng thử sẽ kết thúc trong 24 giờ. Xem chi tiết.',NULL),
  ('retention_1h','试用收益 1 小时内过期','Trial earnings expire in 1h','Thu nhập dùng thử hết hạn trong 1 giờ',NULL,'过期后不能再用于抵扣购机。','After that, they can''t go toward a device purchase.','Sau đó, khoản này không thể dùng để khấu trừ khi mua máy.',NULL,'试用抵扣保留期将在1小时内结束，请查看详情。','Your trial deduction retention ends within 1 hour. View details.','Thời hạn giữ khấu trừ dùng thử sẽ kết thúc trong 1 giờ. Xem chi tiết.',NULL),
  ('retention_end','试用收益已过期','Trial earnings expired','Thu nhập dùng thử đã hết hạn',NULL,'已不能抵扣购机，可选购设备继续使用。','They can no longer go toward a purchase; choose a device to continue.','Không thể khấu trừ khi mua máy nữa; hãy chọn mua thiết bị để tiếp tục.',NULL,'试用抵扣保留期已结束，请查看试用详情。','Your trial deduction retention has ended. View trial details.','Thời hạn giữ khấu trừ dùng thử đã kết thúc. Vui lòng xem chi tiết.',NULL);

INSERT INTO nx_i18n_message_version
  (message_key,version_no,zh_value,en_value,vi_value,translations_json,status,created_at,updated_at,is_deleted)
SELECT CONCAT('notifications.business.',copy.fact_key,'.',part.name),1,
  CASE WHEN part.name='title' THEN copy.title_zh
       WHEN NULLIF(legacy.zh_value,'') IS NOT NULL AND NOT (BINARY legacy.zh_value <=> BINARY copy.legacy_zh) THEN legacy.zh_value
       ELSE copy.body_zh END,
  CASE WHEN part.name='title' THEN copy.title_en
       WHEN NULLIF(legacy.en_value,'') IS NOT NULL AND NOT (BINARY legacy.en_value <=> BINARY copy.legacy_en) THEN legacy.en_value
       ELSE copy.body_en END,
  CASE WHEN part.name='title' THEN copy.title_vi
       WHEN NULLIF(legacy.vi_value,'') IS NOT NULL AND NOT (BINARY legacy.vi_value <=> BINARY copy.legacy_vi) THEN legacy.vi_value
       ELSE copy.body_vi END,
  CASE WHEN part.name='title' THEN copy.title_other
       ELSE JSON_MERGE_PATCH(COALESCE(copy.body_other,JSON_OBJECT()),COALESCE((
         SELECT JSON_OBJECTAGG(languages.code,JSON_UNQUOTE(JSON_EXTRACT(legacy.translations_json,CONCAT('$.',JSON_QUOTE(languages.code)))))
         FROM JSON_TABLE(COALESCE(JSON_KEYS(legacy.translations_json),JSON_ARRAY()),'$[*]'
                        COLUMNS (code VARCHAR(32) PATH '$')) languages
         WHERE NULLIF(JSON_UNQUOTE(JSON_EXTRACT(legacy.translations_json,CONCAT('$.',JSON_QUOTE(languages.code)))),'') IS NOT NULL
           AND NOT (BINARY JSON_UNQUOTE(JSON_EXTRACT(legacy.translations_json,CONCAT('$.',JSON_QUOTE(languages.code))))
               <=> BINARY JSON_UNQUOTE(JSON_EXTRACT(copy.legacy_other,CONCAT('$.',JSON_QUOTE(languages.code)))))
       ),JSON_OBJECT())) END,
  'PUBLISHED',NOW(),NOW(),0
FROM b161_notification_copy copy
CROSS JOIN (SELECT 'title' name UNION ALL SELECT 'body') part
LEFT JOIN nx_i18n_message_version legacy ON legacy.id=(
  SELECT v.id FROM nx_i18n_message_version v
  WHERE v.message_key=CONCAT('notifications.business.',copy.fact_key) AND v.status='PUBLISHED' AND v.is_deleted=0
  ORDER BY v.version_no DESC LIMIT 1
)
WHERE NOT EXISTS (
  SELECT 1 FROM nx_i18n_message_version v
  WHERE v.message_key=CONCAT('notifications.business.',copy.fact_key,'.',part.name)
);
INSERT IGNORE INTO nx_i18n_message (message_key,locale,message_value,status,created_at,updated_at,is_deleted)
SELECT v.message_key,l.locale,CASE l.code WHEN 'en' THEN v.en_value WHEN 'vi' THEN v.vi_value
       WHEN 'zh' THEN v.zh_value ELSE JSON_UNQUOTE(JSON_EXTRACT(v.translations_json,CONCAT('$.',l.code))) END,
       1,NOW(),NOW(),0
FROM nx_i18n_message_version v
JOIN b161_notification_copy copy ON v.message_key IN (CONCAT('notifications.business.',copy.fact_key,'.title'),
                                                     CONCAT('notifications.business.',copy.fact_key,'.body'))
JOIN (SELECT 'zh' code,'zh-CN' locale UNION ALL SELECT 'en','en-US' UNION ALL SELECT 'vi','vi-VN'
      UNION ALL SELECT 'id','id-ID' UNION ALL SELECT 'ms','ms-MY' UNION ALL SELECT 'fil','fil-PH'
      UNION ALL SELECT 'ru','ru-RU' UNION ALL SELECT 'kk','kk-KZ' UNION ALL SELECT 'uz','uz-UZ') l
WHERE v.version_no=1 AND v.status='PUBLISHED' AND v.is_deleted=0
  AND (l.code IN ('en','vi','zh') OR JSON_CONTAINS_PATH(v.translations_json,'one',CONCAT('$.',l.code)));
DROP TEMPORARY TABLE b161_notification_copy;
COMMIT;
