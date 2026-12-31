-- MQ 达到重试上限或进程崩溃后，使用原已提交出站事件恢复缺失分账。
CREATE TABLE fund_split_retry (
    order_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    order_no VARCHAR(64) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error VARCHAR(255) NULL,
    KEY idx_fund_split_retry_due (next_retry_at,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 商城收货时冻结通用入账净额和逐笔已包含退款（失败重试可能复用旧 refund.id）。
ALTER TABLE orders ADD COLUMN funding_settlement_paid BIGINT NULL;
ALTER TABLE orders ADD COLUMN funding_settlement_refund_max_id BIGINT NULL;
ALTER TABLE split_snapshot ADD COLUMN funding_paid_amount BIGINT NULL;

CREATE TABLE fund_settlement_included_refund (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    order_id BIGINT UNSIGNED NOT NULL,
    amount BIGINT NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_fund_included_refund_order (order_id,refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
