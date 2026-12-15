-- B303. Run before 20261215_b303_important_notices.sql on a fresh installation.
-- The original migration already on test uses a no-op for every existing event key.
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS nx_important_notice_template (
  event_key VARCHAR(32) NOT NULL PRIMARY KEY,
  category VARCHAR(16) NOT NULL,
  enabled TINYINT NOT NULL DEFAULT 0,
  content_json JSON NOT NULL,
  target_type VARCHAR(16) NOT NULL,
  im_tool VARCHAR(16) NULL,
  im_link VARCHAR(500) NULL,
  page_route VARCHAR(255) NULL,
  valid_days INT NOT NULL DEFAULT 7,
  version BIGINT NOT NULL DEFAULT 1,
  enabled_at DATETIME(6) NULL,
  updated_by BIGINT NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

START TRANSACTION;
SET @empty_copy = '{"zh":{"title":"","body":"","reward":"","note":"","buttonLabel":""},"en":{"title":"","body":"","reward":"","note":"","buttonLabel":""},"vi":{"title":"","body":"","reward":"","note":"","buttonLabel":""}}';
INSERT INTO nx_important_notice_template (event_key,category,enabled,content_json,target_type) VALUES
  ('VRANK_V1','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V2','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V3','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V4','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V5','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V6','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V7','CONGRATS',0,@empty_copy,'IM'),
  ('VRANK_V8','CONGRATS',0,@empty_copy,'IM'),
  ('FIRST_PURCHASE','CONGRATS',0,@empty_copy,'IM'),
  ('FIRST_WITHDRAWAL','CONGRATS',0,@empty_copy,'IM'),
  ('WITHDRAWAL_FROZEN','FUNDS',0,'{
    "zh":{"title":"提现已暂停","body":"款项暂不可用，客服可以帮你核查。","reward":"","note":"","buttonLabel":"联系客服"},
    "en":{"title":"Withdrawal paused","body":"These funds are temporarily unavailable. Support can help review this.","reward":"","note":"","buttonLabel":"Contact support"},
    "vi":{"title":"Lệnh rút đang tạm dừng","body":"Khoản tiền tạm thời chưa khả dụng. Bộ phận hỗ trợ có thể kiểm tra giúp bạn.","reward":"","note":"","buttonLabel":"Liên hệ hỗ trợ"}
  }','SUPPORT_CHAT'),
  ('PURCHASE_REVIEW','FUNDS',0,'{
    "zh":{"title":"付款正在确认中","body":"请勿再次付款。需要帮助可以联系客服。","reward":"","note":"","buttonLabel":"联系客服"},
    "en":{"title":"Confirming your payment","body":"Please do not pay again. Contact support if you need help.","reward":"","note":"","buttonLabel":"Contact support"},
    "vi":{"title":"Đang xác nhận thanh toán","body":"Vui lòng không thanh toán lại. Liên hệ hỗ trợ nếu bạn cần giúp đỡ.","reward":"","note":"","buttonLabel":"Liên hệ hỗ trợ"}
  }','SUPPORT_CHAT')
ON DUPLICATE KEY UPDATE event_key=nx_important_notice_template.event_key;

-- Existing installations may have partially customized translations.
-- Match the exact old body per locale. Never replace an entire operator-edited translation.
UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.zh.body','款项暂不可用，客服可以帮你核查。')
 WHERE event_key='WITHDRAWAL_FROZEN'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.zh.body'))=BINARY '款项暂不可用，请联系客服。';

UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.en.body','These funds are temporarily unavailable. Support can help review this.')
 WHERE event_key='WITHDRAWAL_FROZEN'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.en.body'))=BINARY 'The funds are temporarily unavailable; please contact support.';

UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.vi.body','Khoản tiền tạm thời chưa khả dụng. Bộ phận hỗ trợ có thể kiểm tra giúp bạn.')
 WHERE event_key='WITHDRAWAL_FROZEN'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.vi.body'))=BINARY 'Khoản tiền tạm thời chưa khả dụng, vui lòng liên hệ hỗ trợ.';

UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.zh.body','请勿再次付款。需要帮助可以联系客服。')
 WHERE event_key='PURCHASE_REVIEW'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.zh.body'))=BINARY '客服会协助处理，请勿再次付款。';

UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.en.body','Please do not pay again. Contact support if you need help.')
 WHERE event_key='PURCHASE_REVIEW'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.en.body'))=BINARY 'Support will help; please do not pay again.';

UPDATE nx_important_notice_template
   SET content_json=JSON_SET(content_json,'$.vi.body','Vui lòng không thanh toán lại. Liên hệ hỗ trợ nếu bạn cần giúp đỡ.')
 WHERE event_key='PURCHASE_REVIEW'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.vi.body'))=BINARY 'Bộ phận hỗ trợ sẽ giúp bạn, vui lòng không thanh toán lại.';

UPDATE nx_important_notice_template
   SET content_json=JSON_INSERT(content_json,'$.zh.reward','','$.en.reward','','$.vi.reward','')
 WHERE version=1 AND updated_by IS NULL AND enabled=0
   AND JSON_CONTAINS_PATH(content_json,'all','$.zh.reward','$.en.reward','$.vi.reward')=0;
COMMIT;
