-- 旧退款已有可能提交外部渠道，缺少请求领取证据时只能查原号。
ALTER TABLE refund ADD COLUMN dispatch_state VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE refund ADD COLUMN dispatch_token VARCHAR(64) NULL;
ALTER TABLE refund ADD COLUMN dispatch_started_at DATETIME NULL;
ALTER TABLE refund ADD COLUMN dispatch_attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE refund ADD COLUMN dispatch_detail_json TEXT NULL;
ALTER TABLE refund ADD COLUMN dispatch_error VARCHAR(255) NULL;
CREATE INDEX idx_refund_dispatch_status ON refund (status,dispatch_state,id);

CREATE TABLE refund_dispatch_history (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    refund_id BIGINT UNSIGNED NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    payer_merchant_no VARCHAR(128) NULL,
    amount BIGINT NOT NULL,
    original_amount BIGINT NOT NULL,
    third_refund_no VARCHAR(128) NULL,
    dispatch_state VARCHAR(16) NOT NULL,
    dispatch_error VARCHAR(255) NULL,
    dispatch_detail_json TEXT NULL,
    review_status VARCHAR(16) NOT NULL DEFAULT 'ARCHIVED',
    last_checked_at DATETIME NULL,
    archived_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_refund_history_order (order_no,review_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
