-- B303. No menu, role, permission, wallet, award or client activation changes here.
SET NAMES utf8mb4;

SET @ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='nx_support_agent_profile' AND column_name='im_tool'
), 'SELECT 1', 'ALTER TABLE nx_support_agent_profile ADD COLUMN im_tool VARCHAR(16) NULL');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='nx_support_agent_profile' AND column_name='im_link'
), 'SELECT 1', 'ALTER TABLE nx_support_agent_profile ADD COLUMN im_link VARCHAR(500) NULL');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- Find deliveries since activation even if the checkout outbox record is absent.
SET @ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
    AND table_name='nx_order_state_history' AND index_name='idx_order_delivery_time_no'
), 'SELECT 1', 'ALTER TABLE nx_order_state_history ADD INDEX idx_order_delivery_time_no (to_state,created_at,order_no)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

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

CREATE TABLE IF NOT EXISTS nx_important_notice (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  notice_no VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT NOT NULL,
  event_key VARCHAR(32) NOT NULL,
  source_id BIGINT NOT NULL,
  source_key VARCHAR(128) NOT NULL,
  dedup_key VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL,
  occurred_at DATETIME(6) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  expires_at DATETIME(6) NOT NULL,
  shown_at DATETIME(6) NULL,
  acted_at DATETIME(6) NULL,
  UNIQUE KEY uk_important_notice_no (notice_no),
  UNIQUE KEY uk_important_notice_event (event_key,dedup_key),
  KEY idx_important_notice_source (user_id,event_key,source_key),
  KEY idx_important_notice_queue (user_id,status,expires_at),
  KEY idx_important_notice_stats (event_key,status,user_id),
  KEY idx_important_notice_expiry (status,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @empty_copy = '{"zh":{"title":"","body":"","note":"","buttonLabel":""},"en":{"title":"","body":"","note":"","buttonLabel":""},"vi":{"title":"","body":"","note":"","buttonLabel":""}}';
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
    "zh":{"title":"提现已暂停","body":"款项暂不可用，请联系客服。","note":"","buttonLabel":"联系客服"},
    "en":{"title":"Withdrawal paused","body":"The funds are temporarily unavailable; please contact support.","note":"","buttonLabel":"Contact support"},
    "vi":{"title":"Lệnh rút đang tạm dừng","body":"Khoản tiền tạm thời chưa khả dụng, vui lòng liên hệ hỗ trợ.","note":"","buttonLabel":"Liên hệ hỗ trợ"}
  }','SUPPORT_CHAT'),
  ('PURCHASE_REVIEW','FUNDS',0,'{
    "zh":{"title":"付款正在确认中","body":"客服会协助处理，请勿再次付款。","note":"","buttonLabel":"联系客服"},
    "en":{"title":"Confirming your payment","body":"Support will help; please do not pay again.","note":"","buttonLabel":"Contact support"},
    "vi":{"title":"Đang xác nhận thanh toán","body":"Bộ phận hỗ trợ sẽ giúp bạn, vui lòng không thanh toán lại.","note":"","buttonLabel":"Liên hệ hỗ trợ"}
  }','SUPPORT_CHAT')
ON DUPLICATE KEY UPDATE event_key=nx_important_notice_template.event_key;
