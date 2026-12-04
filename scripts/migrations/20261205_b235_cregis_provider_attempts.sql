CREATE TABLE IF NOT EXISTS nx_withdrawal_cregis_attempt (
    withdrawal_no VARCHAR(96) NOT NULL,
    payout_attempt_no INT NOT NULL,
    provider_request_key VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL,
    provider_cid BIGINT NULL,
    chain VARCHAR(32) NOT NULL,
    target_address VARCHAR(128) NOT NULL,
    net_receive DECIMAL(18,6) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (withdrawal_no, payout_attempt_no),
    UNIQUE KEY uk_cregis_attempt_provider_key (provider_request_key),
    UNIQUE KEY uk_cregis_attempt_withdrawal_cid (withdrawal_no, provider_cid),
    CONSTRAINT chk_cregis_attempt_no CHECK (payout_attempt_no > 0),
    CONSTRAINT chk_cregis_attempt_cid CHECK (provider_cid > 0),
    CONSTRAINT chk_cregis_attempt_net_receive CHECK (net_receive > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The main row is sufficient evidence only for the original, explicitly recorded Cregis key.
-- A CID from a mismatched create response was never tied to that key; only a verified query can bind it.
INSERT INTO nx_withdrawal_cregis_attempt
    (withdrawal_no, payout_attempt_no, provider_request_key, provider_cid, chain, target_address, net_receive)
SELECT w.withdrawal_no, 1, w.d5_provider_idempotency_key,
       CASE WHEN w.d5_provider_cid > 0
                  AND COALESCE(w.failure_reason, '') <> 'CREGIS_SUBMISSION_ID_MISMATCH'
                  AND COALESCE(w.last_broadcast_error, '') <> 'CREGIS_SUBMISSION_ID_MISMATCH'
            THEN w.d5_provider_cid END,
       w.chain, w.target_address, w.d2_net_receive
  FROM nx_withdrawal_order w
 WHERE w.d5_payout_attempt_no = 1
   AND (w.d5_payout_source = 'provider' OR (w.d5_payout_source IS NULL AND w.d5_provider_cid IS NULL
        AND (w.status IN ('PROCESSING', 'TX_ORPHANED') OR (w.chain = 'USDT-ERC20' AND w.status = 'DEAD'))))
   AND w.chain IN ('USDT-BEP20', 'USDT-ERC20', 'USDT-TRC20')
   AND w.d5_provider_idempotency_key IS NOT NULL AND TRIM(w.d5_provider_idempotency_key) <> ''
   AND BINARY w.d5_provider_idempotency_key = BINARY TRIM(w.d5_provider_idempotency_key)
   AND TRIM(w.target_address) <> '' AND w.d2_net_receive > 0
ON DUPLICATE KEY UPDATE created_at = nx_withdrawal_cregis_attempt.created_at;
