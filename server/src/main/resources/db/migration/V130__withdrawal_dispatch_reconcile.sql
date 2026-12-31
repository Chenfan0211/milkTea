ALTER TABLE withdrawal ADD COLUMN actual_received_amount BIGINT NULL,
    ADD COLUMN provider_settlement_no VARCHAR(128) NULL;
ALTER TABLE promotion_withdrawal_request ADD COLUMN subject_id BIGINT UNSIGNED NULL,
    ADD COLUMN fund_channel VARCHAR(16) NULL;
UPDATE promotion_withdrawal_request r JOIN withdrawal w ON w.id=r.withdrawal_id
SET r.subject_id=w.subject_id,r.fund_channel=w.fund_channel;
CREATE TABLE withdrawal_dispatch_task (
    withdrawal_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    request_no VARCHAR(64) NOT NULL UNIQUE,
    channel VARCHAR(16) NULL,
    merchant_no VARCHAR(64) NULL,
    amount BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_until DATETIME NULL,
    claim_token VARCHAR(36) NULL,
    last_error VARCHAR(255) NULL,
    last_submit_at DATETIME NULL,
    last_query_at DATETIME NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_withdrawal_dispatch_due (state,next_retry_at,lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- Historic approvals may already have reached the provider. Recover by query only.
INSERT INTO withdrawal_dispatch_task(withdrawal_id,request_no,channel,merchant_no,amount,state)
SELECT id,withdraw_no,payout_channel,CASE WHEN JSON_VALID(payee_snapshot) THEN
 CASE WHEN payout_channel='WXPAY' THEN JSON_UNQUOTE(JSON_EXTRACT(payee_snapshot,'$.wxMerchantNo')) ELSE JSON_UNQUOTE(JSON_EXTRACT(payee_snapshot,'$.yeepayMerchantNo')) END ELSE NULL END,amount,'PROCESSING'
FROM withdrawal WHERE deleted=0 AND status IN ('APPROVED','PROCESSING');
