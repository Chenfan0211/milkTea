-- 易宝每日分红实账划转及原路退回请求，金额均为分。
ALTER TABLE promotion_dividend_batch MODIFY COLUMN status VARCHAR(32) NOT NULL;

CREATE TABLE IF NOT EXISTS promotion_dividend_fund_request (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    detail_id BIGINT UNSIGNED NOT NULL,
    direction VARCHAR(8) NOT NULL,
    origin_id BIGINT UNSIGNED NULL,
    request_no VARCHAR(64) NOT NULL,
    parent_merchant_no VARCHAR(64) NOT NULL,
    merchant_no VARCHAR(64) NOT NULL,
    receiver_no VARCHAR(64) NOT NULL,
    amount BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    channel_no VARCHAR(64) NULL,
    detail_no VARCHAR(64) NULL,
    debit_fen BIGINT NULL,
    credit_fen BIGINT NULL,
    fee_fen BIGINT NULL,
    fee_posted TINYINT NOT NULL DEFAULT 0,
    fee_error_message VARCHAR(255) NULL,
    fee_post_time DATETIME NULL,
    error_message VARCHAR(255) NULL,
    last_submit_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_check_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_promotion_dividend_fund_request (request_no),
    KEY idx_promotion_dividend_fund_detail (detail_id,id),
    KEY idx_promotion_dividend_fund_origin (origin_id),
    KEY idx_promotion_dividend_fund_check (status,last_check_time,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商城日分红易宝资金请求';
