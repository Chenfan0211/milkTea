-- 原资金凭证、并发退款释放和可恢复的储值资金任务。
ALTER TABLE payment ADD COLUMN fund_merchant_no VARCHAR(64) NULL;
ALTER TABLE stored_value_funding_return ADD COLUMN release_version BIGINT NULL;
ALTER TABLE stored_value_funding_return ADD COLUMN release_time DATETIME NULL;
ALTER TABLE stored_value_funding_return ADD COLUMN release_evidence_no VARCHAR(128) NULL;

ALTER TABLE stored_value_fund_transfer ADD COLUMN next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE stored_value_fund_transfer ADD COLUMN attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE stored_value_fund_transfer ADD COLUMN claim_token VARCHAR(64) NULL;
ALTER TABLE stored_value_fund_transfer ADD COLUMN lease_until DATETIME NULL;
ALTER TABLE stored_value_fund_transfer ADD COLUMN last_submit_time DATETIME NULL;
ALTER TABLE stored_value_fund_transfer ADD COLUMN last_check_time DATETIME NULL;
ALTER TABLE stored_value_fund_transfer ADD COLUMN inflight_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status IN ('READY','PROCESSING','REVIEW') THEN 1 ELSE NULL END);
CREATE UNIQUE INDEX uk_sv_transfer_inflight ON stored_value_fund_transfer(order_id,inflight_slot);
CREATE INDEX idx_sv_transfer_retry ON stored_value_fund_transfer(status,next_retry_at,id);

CREATE TABLE stored_value_settlement_fund (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    settlement_id BIGINT NOT NULL,
    source_key VARCHAR(200) NOT NULL,
    source_channel VARCHAR(16) NOT NULL,
    payer_merchant_no VARCHAR(64) NULL,
    source_lot_id BIGINT NULL,
    target_amount BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_sv_settlement_fund_rev (settlement_id,revision,source_key),
    KEY idx_sv_settlement_fund_current (settlement_id,status)
);

CREATE TABLE stored_value_settlement_task (
    order_id BIGINT NOT NULL PRIMARY KEY,
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_check_time DATETIME NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    claim_token VARCHAR(64) NULL,
    lease_until DATETIME NULL,
    last_error VARCHAR(255) NULL,
    KEY idx_sv_task_retry (next_retry_at,order_id)
);

ALTER TABLE stored_value_recharge_collect ADD COLUMN next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE stored_value_recharge_collect ADD COLUMN receipt_fee_amount BIGINT NULL;
ALTER TABLE stored_value_recharge_collect ADD COLUMN fee_posted TINYINT NOT NULL DEFAULT 0;
CREATE INDEX idx_sv_collect_retry ON stored_value_recharge_collect(status,next_retry_at,source_no);

CREATE TABLE stored_value_recharge_collect_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source_no VARCHAR(128) NOT NULL,
    request_no VARCHAR(64) NOT NULL,
    merchant_no VARCHAR(64) NOT NULL,
    amount BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    channel_no VARCHAR(128) NULL,
    detail_no VARCHAR(128) NULL,
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_submit_time DATETIME NULL,
    last_check_time DATETIME NULL,
    lease_until DATETIME NULL,
    claim_token VARCHAR(64) NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    error_message VARCHAR(255) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    inflight_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status IN ('PROCESSING','READY','REVIEW') THEN 1 ELSE NULL END),
    UNIQUE KEY uk_sv_collect_request_log (request_no),
    UNIQUE KEY uk_sv_collect_inflight (source_no,inflight_slot),
    KEY idx_sv_collect_request_retry (status,next_retry_at,id)
);

INSERT INTO stored_value_recharge_collect_request(source_no,request_no,merchant_no,amount,status,channel_no,detail_no,last_submit_time,last_check_time)
SELECT source_no,request_no,merchant_no,amount,CASE WHEN status='FAIL' THEN 'PROCESSING' ELSE status END,channel_no,detail_no,updated_at,updated_at
FROM stored_value_recharge_collect
WHERE request_no IS NOT NULL AND merchant_no IS NOT NULL AND amount IS NOT NULL;
