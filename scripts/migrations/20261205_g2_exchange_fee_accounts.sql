-- Ensure the two G2 exchange fee allocation singleton accounts exist on both
-- upgraded and freshly bootstrapped databases (fresh_db DDL-only scripts omit seed INSERTs).
SET NAMES utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_nex_buyback_burn_pool_account (
  id TINYINT PRIMARY KEY,
  balance_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  CONSTRAINT chk_nex_buyback_burn_pool_balance CHECK (balance_usdt >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_fee_buffer_account (
  id TINYINT PRIMARY KEY,
  balance_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  CONSTRAINT chk_topup_fee_buffer_balance CHECK (balance_usdt >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO nx_nex_buyback_burn_pool_account (id, balance_usdt, version)
VALUES (1, 0.000000, 0);

INSERT IGNORE INTO nx_topup_fee_buffer_account (id, balance_usdt, version)
VALUES (1, 0.000000, 0);
