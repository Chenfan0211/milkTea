-- Business entitlement changes and independently evidenced economic/channel recovery.
CREATE TABLE fund_recovery (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    recovery_no VARCHAR(128) NOT NULL,
    biz_type VARCHAR(32) NOT NULL,
    biz_no VARCHAR(128) NOT NULL,
    order_id BIGINT UNSIGNED NULL,
    settlement_id BIGINT UNSIGNED NULL,
    subject_id BIGINT UNSIGNED NOT NULL,
    channel VARCHAR(16) NOT NULL,
    original_request_no VARCHAR(128) NULL,
    original_detail_no VARCHAR(128) NULL,
    target_amount BIGINT NOT NULL,
    local_recovered_amount BIGINT NOT NULL DEFAULT 0,
    channel_returned_amount BIGINT NOT NULL DEFAULT 0,
    receivable_amount BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    next_retry_at DATETIME NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_fund_recovery_no (recovery_no),
    KEY idx_fund_recovery_subject (subject_id,status,id),
    KEY idx_fund_recovery_order (order_id,subject_id,id),
    KEY idx_fund_recovery_biz (biz_type,biz_no,subject_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fund_recovery_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_no VARCHAR(191) NOT NULL,
    recovery_no VARCHAR(128) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    amount BIGINT NOT NULL,
    proof_no VARCHAR(128) NULL,
    operator_id BIGINT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_recovery_event_no (event_no),
    KEY idx_recovery_event_recovery (recovery_no,id),
    KEY idx_recovery_event_proof (event_type,proof_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Non-promotion stored-value refunds also require an immutable business target key.
CREATE TABLE stored_value_refund_target (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    order_id BIGINT UNSIGNED NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_stored_refund_target_order (order_id,refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Historic refund events are reviewed against original ledger evidence before replay.
CREATE TABLE funding_hardening_cutover (
    id TINYINT NOT NULL PRIMARY KEY,
    effective_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB;
INSERT INTO funding_hardening_cutover(id) VALUES(1);

CREATE TABLE fund_refund_retry (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    attempt_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error VARCHAR(255) NULL,
    KEY idx_fund_refund_retry_due (next_retry_at,refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE funding_subsidy (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    subsidy_no VARCHAR(128) NOT NULL,
    biz_no VARCHAR(128) NOT NULL,
    subject_id BIGINT UNSIGNED NOT NULL,
    channel VARCHAR(16) NOT NULL,
    payer_merchant_no VARCHAR(64) NULL,
    amount BIGINT NOT NULL,
    confirmed_amount BIGINT NOT NULL DEFAULT 0,
    proposed_by BIGINT NULL,
    approved_by BIGINT NULL,
    proof_no VARCHAR(128) NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_funding_subsidy_no (subsidy_no),
    UNIQUE KEY uk_funding_subsidy_proof (channel,proof_no),
    KEY idx_funding_subsidy_biz (biz_no,subject_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Stable key only for the new funding case types. Legacy records keep their original identity.
ALTER TABLE reconcile_issue ADD COLUMN funding_key VARCHAR(191) NULL;
ALTER TABLE reconcile_issue ADD UNIQUE KEY uk_reconcile_funding_key (funding_key);

CREATE TABLE fund_reconcile_action (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    issue_id BIGINT UNSIGNED NOT NULL,
    operator_id BIGINT NULL,
    action VARCHAR(32) NOT NULL,
    previous_status VARCHAR(24) NOT NULL,
    new_status VARCHAR(24) NOT NULL,
    proof_no VARCHAR(128) NULL,
    reason VARCHAR(255) NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_fund_reconcile_action (issue_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
