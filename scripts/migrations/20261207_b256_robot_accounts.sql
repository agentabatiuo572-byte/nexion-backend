SET NAMES utf8mb4;

-- Robot identities and balances are never inserted into nx_user or nx_user_wallet.
CREATE TABLE IF NOT EXISTS nx_robot_account (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  phone VARCHAR(9) NULL,
  previous_phone_masked VARCHAR(16) NULL,
  phone_changed_at DATETIME(6) NULL,
  nickname VARCHAR(64) NOT NULL,
  language VARCHAR(8) NOT NULL,
  login_password_hash VARCHAR(128) NOT NULL,
  payment_pin_hash VARCHAR(128) NOT NULL,
  otp_ciphertext VARCHAR(192) NOT NULL,
  invite_code VARCHAR(32) NOT NULL,
  support_agent_id BIGINT NOT NULL,
  support_assignment_version BIGINT NOT NULL DEFAULT 1,
  sponsor_id BIGINT NULL,
  f3_leg CHAR(1) NULL,
  tags JSON NOT NULL,
  remark VARCHAR(200) NULL,
  avatar_url VARCHAR(512) NULL,
  rank_code CHAR(2) NOT NULL DEFAULT 'V0',
  rank_source VARCHAR(8) NOT NULL DEFAULT 'AUTO',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  registered_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_robot_phone(phone),
  UNIQUE KEY uk_robot_invite_code(invite_code),
  KEY idx_robot_sponsor(sponsor_id),
  KEY idx_robot_support(support_agent_id),
  CONSTRAINT fk_robot_sponsor FOREIGN KEY(sponsor_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 AUTO_INCREMENT=900000000000;

CREATE TABLE IF NOT EXISTS nx_robot_control (
  id TINYINT PRIMARY KEY,
  last_phone INT UNSIGNED NULL
) ENGINE=InnoDB;
-- Keep topology changes and reservations of verified phone numbers on distinct rows.
INSERT IGNORE INTO nx_robot_control(id) VALUES (1), (2);

CREATE TABLE IF NOT EXISTS nx_robot_wallet (
  user_id BIGINT PRIMARY KEY,
  usdt DECIMAL(24,8) NOT NULL DEFAULT 0,
  uvt DECIMAL(24,8) NOT NULL DEFAULT 0,
  CONSTRAINT fk_robot_wallet_account FOREIGN KEY(user_id) REFERENCES nx_robot_account(id),
  CONSTRAINT chk_robot_wallet_balances CHECK (usdt >= 0 AND uvt >= 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_wallet_entry (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  bill_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  asset VARCHAR(4) NOT NULL,
  amount DECIMAL(24,8) NOT NULL,
  balance_after DECIMAL(24,8) NOT NULL,
  category VARCHAR(32) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_robot_wallet_bill(bill_no),
  KEY idx_robot_wallet_entries(user_id, id),
  CONSTRAINT fk_robot_entry_account FOREIGN KEY(user_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_clawback_due (
  user_id BIGINT NOT NULL,
  asset VARCHAR(4) NOT NULL,
  amount DECIMAL(24,8) NOT NULL,
  PRIMARY KEY (user_id,asset),
  CONSTRAINT fk_robot_clawback_wallet FOREIGN KEY (user_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_clawback_item (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  asset VARCHAR(4) NOT NULL,
  reference_no VARCHAR(96) NOT NULL,
  remaining DECIMAL(24,8) NOT NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_robot_clawback_reference (user_id,asset,reference_no),
  KEY idx_robot_clawback_item_order (user_id,asset,id),
  CONSTRAINT fk_robot_clawback_item_wallet FOREIGN KEY (user_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_operation (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  actor VARCHAR(128) NOT NULL,
  action VARCHAR(40) NOT NULL,
  before_value JSON NULL,
  after_value JSON NULL,
  note VARCHAR(200) NULL,
  command_key VARCHAR(128) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY idx_robot_operation_user(user_id, id),
  CONSTRAINT fk_robot_operation_account FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_payout_destination (
  user_id BIGINT NOT NULL,
  network VARCHAR(24) NOT NULL,
  account_ciphertext VARCHAR(512) NOT NULL,
  name_ciphertext VARCHAR(512) NULL,
  effective_at DATETIME(6) NOT NULL,
  PRIMARY KEY (user_id,network),
  CONSTRAINT fk_robot_destination_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

-- This table has no integration with the real D2 payout queue or provider workers.
CREATE TABLE IF NOT EXISTS nx_robot_withdrawal (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  withdrawal_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  network VARCHAR(24) NOT NULL,
  account_ciphertext VARCHAR(512) NOT NULL,
  name_ciphertext VARCHAR(512) NULL,
  amount_usdt DECIMAL(24,8) NOT NULL,
  fee_usdt DECIMAL(24,8) NOT NULL,
  fee_uvt DECIMAL(24,8) NOT NULL,
  network_fee DECIMAL(24,8) NULL,
  net_receive DECIMAL(24,8) NULL,
  use_nex_fee_offset BOOLEAN NOT NULL DEFAULT FALSE,
  policy_version VARCHAR(128) NULL,
  request_key VARCHAR(128) NULL,
  request_hash CHAR(64) NULL,
  status VARCHAR(12) NOT NULL DEFAULT 'REVIEWING',
  submitted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  finished_at DATETIME(6) NULL,
  UNIQUE KEY uk_robot_withdrawal_no(withdrawal_no),
  UNIQUE KEY uk_robot_withdraw_request(user_id,request_key),
  KEY idx_robot_withdraw_pending(status,id),
  KEY idx_robot_withdraw_user(user_id,network,status,id),
  CONSTRAINT fk_robot_withdraw_account FOREIGN KEY (user_id) REFERENCES nx_robot_wallet(user_id),
  CONSTRAINT chk_robot_withdraw_amount CHECK (amount_usdt > 0 AND fee_usdt >= 0 AND fee_uvt >= 0),
  CONSTRAINT chk_robot_withdraw_status CHECK (status IN ('REVIEWING','ARRIVED','RETURNED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_bank_quote (
  quote_no VARCHAR(35) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  account_ciphertext VARCHAR(512) NOT NULL,
  name_ciphertext VARCHAR(512) NOT NULL,
  amount_usdt DECIMAL(24,8) NOT NULL,
  fee_usdt DECIMAL(24,8) NOT NULL,
  rate_vnd DECIMAL(16,6) NOT NULL,
  amount_vnd BIGINT NOT NULL,
  d7_version BIGINT NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  withdrawal_no VARCHAR(96) NULL,
  submit_key VARCHAR(128) NULL,
  abandoned BOOLEAN NOT NULL DEFAULT FALSE,
  UNIQUE KEY uk_robot_bank_order(withdrawal_no),
  UNIQUE KEY uk_robot_bank_request(user_id,submit_key),
  KEY idx_robot_bank_user(user_id,expires_at),
  CONSTRAINT fk_robot_bank_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id),
  CONSTRAINT fk_robot_bank_order FOREIGN KEY (withdrawal_no) REFERENCES nx_robot_withdrawal(withdrawal_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_order (
  order_no VARCHAR(96) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  sku_id VARCHAR(96) NOT NULL,
  product_name VARCHAR(255) NOT NULL,
  quantity INT UNSIGNED NOT NULL,
  amount_usdt DECIMAL(24,8) NOT NULL,
  source VARCHAR(16) NOT NULL,
  purchase_day DATE NOT NULL,
  status VARCHAR(16) NOT NULL,
  KEY idx_robot_order_user(user_id,purchase_day,order_no),
  CONSTRAINT fk_robot_order_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_purchase (
  order_no VARCHAR(96) PRIMARY KEY,
  product_id BIGINT NOT NULL,
  create_key VARCHAR(128) NOT NULL,
  placed_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  paid_at DATETIME(6) NULL,
  refunded_at DATETIME(6) NULL,
  hidden BOOLEAN NOT NULL DEFAULT FALSE,
  KEY idx_robot_purchase_create_key(create_key),
  CONSTRAINT fk_robot_purchase_order FOREIGN KEY (order_no) REFERENCES nx_robot_order(order_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_voucher (
  user_id BIGINT NOT NULL,
  voucher_id VARCHAR(64) NOT NULL,
  grant_id VARCHAR(64) NULL,
  grant_status VARCHAR(12) NOT NULL DEFAULT 'UNCLAIMED',
  used_order_no VARCHAR(96) NULL,
  redeemed_amount_usdt DECIMAL(24,8) NULL,
  popup_last_seen_at BIGINT NOT NULL DEFAULT 0,
  popup_session_count INT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id,voucher_id),
  UNIQUE KEY uk_robot_voucher_grant(grant_id),
  UNIQUE KEY uk_robot_voucher_order(used_order_no),
  CONSTRAINT fk_robot_voucher_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id),
  CONSTRAINT fk_robot_voucher_order FOREIGN KEY (used_order_no) REFERENCES nx_robot_order(order_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_sale_volume (
  order_no VARCHAR(96) PRIMARY KEY,
  amount_usdt DECIMAL(24,8) NOT NULL,
  compute_points BIGINT NOT NULL,
  binary_day DATE NOT NULL,
  pool_day DATE NOT NULL,
  CONSTRAINT fk_robot_sale_order FOREIGN KEY (order_no) REFERENCES nx_robot_order(order_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_sale_upline (
  read_id BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
  order_no VARCHAR(96) NOT NULL,
  layer_no SMALLINT UNSIGNED NOT NULL,
  beneficiary_id BIGINT NOT NULL,
  f3_leg CHAR(1) NULL,
  usdt DECIMAL(24,8) NOT NULL,
  uvt DECIMAL(24,8) NOT NULL,
  unlock_at DATETIME(6) NOT NULL,
  status VARCHAR(10) NOT NULL,
  PRIMARY KEY (order_no, layer_no),
  KEY idx_robot_sale_recipient(beneficiary_id,status,unlock_at),
  KEY idx_robot_sale_unlock(status,unlock_at),
  CONSTRAINT fk_robot_sale_upline_order FOREIGN KEY (order_no) REFERENCES nx_robot_sale_volume(order_no),
  CONSTRAINT fk_robot_sale_beneficiary FOREIGN KEY (beneficiary_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_pool_period (
  kind VARCHAR(12) NOT NULL,
  end_day DATE NOT NULL,
  start_day DATE NOT NULL,
  sale_usdt DECIMAL(24,8) NOT NULL,
  payout_usdt DECIMAL(24,8) NOT NULL,
  settled_on DATE NOT NULL,
  PRIMARY KEY (kind,end_day)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_pool_award (
  read_id BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
  kind VARCHAR(12) NOT NULL,
  end_day DATE NOT NULL,
  user_id BIGINT NOT NULL,
  basis DECIMAL(24,8) NOT NULL,
  raw_usdt DECIMAL(24,8) NOT NULL,
  payout_usdt DECIMAL(24,8) NOT NULL,
  unlock_at DATETIME(6) NOT NULL,
  credited BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (kind,end_day,user_id),
  KEY idx_robot_pool_user(user_id,kind,end_day),
  CONSTRAINT fk_robot_pool_award_period FOREIGN KEY (kind,end_day) REFERENCES nx_robot_pool_period(kind,end_day),
  CONSTRAINT fk_robot_pool_award_wallet FOREIGN KEY (user_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_rank_reached (
  user_id BIGINT NOT NULL,
  rank_code CHAR(2) NOT NULL,
  reached_at DATETIME(6) NOT NULL,
  PRIMARY KEY (user_id,rank_code),
  CONSTRAINT fk_robot_rank_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_rank_change (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  rank_code CHAR(2) NOT NULL,
  changed_at DATETIME(6) NOT NULL,
  KEY idx_robot_rank_change(user_id,changed_at,id),
  CONSTRAINT fk_robot_rank_history_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_rank_reward (
  user_id BIGINT NOT NULL,
  rank_code CHAR(2) NOT NULL,
  reward_id VARCHAR(96) NOT NULL,
  reward_type VARCHAR(12) NOT NULL,
  reward_ref VARCHAR(96) NULL,
  quantity DECIMAL(24,8) NOT NULL,
  PRIMARY KEY (user_id,rank_code,reward_id),
  CONSTRAINT fk_robot_rank_reward_reach FOREIGN KEY (user_id,rank_code) REFERENCES nx_robot_rank_reached(user_id,rank_code)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_rank_eval (
  user_id BIGINT PRIMARY KEY,
  evaluated_at DATETIME(6) NOT NULL,
  CONSTRAINT fk_robot_rank_eval FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_salary_claim (
  read_id BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
  user_id BIGINT NOT NULL,
  month_start DATE NOT NULL,
  rank_code CHAR(2) NOT NULL,
  amount_usdt DECIMAL(24,8) NOT NULL,
  request_key VARCHAR(96) NOT NULL,
  claim_no VARCHAR(48) NOT NULL,
  claimable_from DATETIME(6) NOT NULL,
  claimed_at DATETIME(6) NOT NULL,
  PRIMARY KEY (user_id,month_start),
  UNIQUE KEY uk_robot_salary_key(user_id,request_key),
  CONSTRAINT fk_robot_salary_wallet FOREIGN KEY (user_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_withdrawal_abandoned (
  user_id BIGINT NOT NULL,
  request_key VARCHAR(128) NOT NULL,
  abandoned_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,request_key),
  CONSTRAINT fk_robot_withdraw_abandon_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_device (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  purchase_sku VARCHAR(96) NULL,
  phone_device BOOLEAN NOT NULL,
  slot_state VARCHAR(12) NOT NULL,
  daily_usdt DECIMAL(24,8) NOT NULL,
  daily_uvt DECIMAL(24,8) NOT NULL,
  KEY idx_robot_device_slots(user_id,slot_state,id),
  CONSTRAINT fk_robot_device_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id),
  CONSTRAINT fk_robot_device_order FOREIGN KEY (order_no) REFERENCES nx_robot_order(order_no),
  CONSTRAINT chk_robot_device_slot CHECK (slot_state IN ('ACTIVE','INVENTORY','STOPPED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_device_earning (
  device_id BIGINT NOT NULL,
  business_day DATE NOT NULL,
  usdt DECIMAL(24,8) NOT NULL,
  uvt DECIMAL(24,8) NOT NULL,
  PRIMARY KEY (device_id,business_day),
  CONSTRAINT fk_robot_earning_device FOREIGN KEY (device_id) REFERENCES nx_robot_device(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_status_history (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  enabled BOOLEAN NOT NULL,
  changed_at DATETIME(6) NOT NULL,
  KEY idx_robot_status_user(user_id,changed_at,id),
  CONSTRAINT fk_robot_status_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_earning_referral (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  device_id BIGINT NOT NULL,
  business_day DATE NOT NULL,
  layer_no TINYINT NOT NULL,
  beneficiary_id BIGINT NOT NULL,
  policy_version BIGINT NOT NULL,
  price_usdt DECIMAL(24,8) NOT NULL,
  usdt DECIMAL(24,8) NOT NULL,
  uvt DECIMAL(24,8) NOT NULL,
  release_at DATETIME(6) NOT NULL,
  released_at DATETIME(6) NULL,
  UNIQUE KEY uk_robot_earning_referral(device_id,business_day,layer_no),
  KEY idx_robot_referral_release(released_at,release_at,id),
  CONSTRAINT fk_robot_referral_earning FOREIGN KEY (device_id,business_day)
    REFERENCES nx_robot_device_earning(device_id,business_day),
  CONSTRAINT fk_robot_referral_account FOREIGN KEY (beneficiary_id) REFERENCES nx_robot_wallet(user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_session (
  session_id CHAR(36) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  surface VARCHAR(8) NOT NULL,
  installation_id VARCHAR(128) NOT NULL,
  login_attempt_id VARCHAR(80) NOT NULL,
  execution_supported BOOLEAN NOT NULL,
  device_name VARCHAR(128) NOT NULL,
  refresh_hash CHAR(64) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  last_active_at DATETIME(6) NOT NULL,
  revoked BOOLEAN NOT NULL DEFAULT FALSE,
  UNIQUE KEY uk_robot_refresh(refresh_hash),
  KEY idx_robot_session_user(user_id,revoked,surface),
  CONSTRAINT fk_robot_session_identity FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_otp_challenge (
  challenge_no VARCHAR(48) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  credential_phone VARCHAR(9) NULL,
  expires_at DATETIME(6) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  consumed BOOLEAN NOT NULL DEFAULT FALSE,
  KEY idx_robot_challenge_account(user_id),
  CONSTRAINT fk_robot_challenge_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_auth_guard (
  user_id BIGINT PRIMARY KEY,
  failed_attempts INT NOT NULL,
  window_until DATETIME(6) NOT NULL,
  CONSTRAINT fk_robot_auth_guard_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

START TRANSACTION;
INSERT IGNORE INTO nx_admin_menu
  (menu_code, menu_name, menu_name_zh, parent_id, route_path, sort_order, status, is_deleted)
SELECT 'C7', '机器人管理', '机器人管理', id, '/users/robots', 7, 1, 0
FROM nx_admin_menu WHERE menu_code='C' AND is_deleted=0;

INSERT IGNORE INTO nx_admin_permission
  (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted)
SELECT 'user_c7_read', 'C7 机器人管理-查看', 'API', '/users/robots', 'READ', 0, id, 1, 0
FROM nx_admin_menu WHERE menu_code='C7' AND is_deleted=0
UNION ALL
SELECT 'user_c7_write', 'C7 机器人管理-操作', 'API', '/users/robots', 'WRITE', 0, id, 1, 0
FROM nx_admin_menu WHERE menu_code='C7' AND is_deleted=0;

INSERT IGNORE INTO nx_admin_role_permission(role_id, permission_id, is_deleted)
SELECT r.id, p.id, 0 FROM nx_admin_role r JOIN nx_admin_permission p
  ON p.permission_code IN ('user_c7_read', 'user_c7_write') AND p.is_deleted=0
WHERE r.role_code='SUPER_ADMIN' AND r.status=1 AND r.is_deleted=0;

INSERT IGNORE INTO nx_admin_role_menu(role_id, menu_id, is_deleted)
SELECT r.id, m.id, 0 FROM nx_admin_role r JOIN nx_admin_menu m ON m.menu_code='C7' AND m.is_deleted=0
WHERE r.role_code='SUPER_ADMIN' AND r.status=1 AND r.is_deleted=0;
COMMIT;

CREATE TABLE IF NOT EXISTS nx_robot_trial (
    user_id BIGINT NOT NULL PRIMARY KEY,
    claim_no VARCHAR(48) NOT NULL,
    sku VARCHAR(64) NOT NULL,
    product_name VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL,
    days INT NOT NULL,
    grace_days INT NOT NULL,
    extension_days INT NOT NULL,
    daily_usdt DECIMAL(28,12) NOT NULL,
    daily_uvt DECIMAL(28,12) NOT NULL,
    offset_cap DECIMAL(28,12) NULL,
    price DECIMAL(28,12) NOT NULL,
    claimed_at DATETIME NOT NULL,
    expires_at DATETIME NOT NULL,
    closed_at DATETIME NULL,
    shadow_usdt DECIMAL(28,12) NULL,
    shadow_uvt DECIMAL(28,12) NULL,
    policy VARCHAR(32) NULL,
    reward_usdt DECIMAL(28,12) NULL,
    reward_uvt DECIMAL(28,12) NULL,
    discount DECIMAL(28,12) NULL,
    amount DECIMAL(28,12) NULL,
    order_no VARCHAR(48) NULL,
    reason VARCHAR(80) NULL,
    version BIGINT NOT NULL DEFAULT 1,
    UNIQUE KEY uk_robot_trial_order (order_no)
);

CREATE TABLE IF NOT EXISTS nx_robot_conversation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    conversation_no VARCHAR(48) NOT NULL,
    last_message_id BIGINT NULL,
    user_read_through BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_robot_conversation_user (user_id),
    UNIQUE KEY uk_robot_conversation_no (conversation_no)
) AUTO_INCREMENT=910000000000;

CREATE TABLE IF NOT EXISTS nx_robot_support_message (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    conversation_id BIGINT NOT NULL,
    sender_id BIGINT NOT NULL,
    sender_type VARCHAR(8) NOT NULL,
    sender_name VARCHAR(128) NOT NULL,
    body VARCHAR(4000) NOT NULL,
    command_key VARCHAR(128) NOT NULL,
    client_message_id VARCHAR(128) NULL,
    attachment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_robot_support_command (conversation_id,sender_id,command_key),
    KEY idx_robot_support_history (conversation_id,id),
    KEY idx_robot_support_command (sender_type,sender_id,command_key)
) AUTO_INCREMENT=920000000000;

CREATE TABLE IF NOT EXISTS nx_robot_support_tag (
    user_id BIGINT NOT NULL,
    tag VARCHAR(64) NOT NULL,
    PRIMARY KEY (user_id,tag)
);

CREATE TABLE IF NOT EXISTS nx_robot_support_note (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    author_id BIGINT NOT NULL,
    author_name VARCHAR(128) NOT NULL,
    body VARCHAR(1000) NOT NULL,
    command_key VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uk_robot_note_command (user_id,author_id,command_key)
);

CREATE TABLE IF NOT EXISTS nx_robot_promotion_quote (
    quote_id VARCHAR(48) NOT NULL PRIMARY KEY,
    buyer_id BIGINT NOT NULL,
    activity_id VARCHAR(80) NULL,
    order_no VARCHAR(96) NULL,
    snapshot JSON NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    status VARCHAR(16) NOT NULL,
    UNIQUE KEY uk_robot_promotion_order (order_no),
    KEY idx_robot_promotion_usage (activity_id,status)
);

CREATE TABLE IF NOT EXISTS nx_robot_purchase_item (
    order_no VARCHAR(96) NOT NULL,
    sku_id VARCHAR(96) NOT NULL,
    product_id BIGINT NOT NULL,
    product_name VARCHAR(255) NOT NULL,
    quantity INT UNSIGNED NOT NULL,
    unit_price_usdt DECIMAL(24,8) NOT NULL,
    discount_usdt DECIMAL(24,8) NOT NULL,
    promotion_discount_usdt DECIMAL(24,8) NOT NULL,
    line_position INT UNSIGNED NOT NULL,
    PRIMARY KEY (order_no,sku_id),
    CONSTRAINT fk_robot_purchase_item FOREIGN KEY (order_no) REFERENCES nx_robot_purchase(order_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_support_attachment LIKE nx_support_attachment;
CREATE TABLE IF NOT EXISTS nx_robot_support_attachment_command LIKE nx_support_attachment_command;
