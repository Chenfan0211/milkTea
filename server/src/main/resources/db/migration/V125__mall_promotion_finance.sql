-- 新商城规则与历史团长快照并存。金额均为整数分。
ALTER TABLE orders
    ADD COLUMN promotion_owner_user_id BIGINT UNSIGNED NULL,
    ADD COLUMN promotion_owner_subject_id BIGINT UNSIGNED NULL,
    ADD COLUMN promotion_rule_version BIGINT NULL,
    ADD COLUMN promotion_snapshot TEXT NULL,
    ADD COLUMN promotion_first_order TINYINT NULL,
    ADD COLUMN promotion_commission BIGINT NULL,
    ADD COLUMN promotion_region_reward BIGINT NULL,
    ADD COLUMN promotion_settlement_paid BIGINT NULL,
    ADD COLUMN promotion_settlement_cost BIGINT NULL,
    ADD COLUMN promotion_settlement_refund_max_id BIGINT UNSIGNED NULL;

CREATE TABLE IF NOT EXISTS mall_promotion_first_order (
    user_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id), UNIQUE KEY uk_promotion_first_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 已收货的真实商城旧单占用首单资格；不修改旧单分账金额。
INSERT IGNORE INTO mall_promotion_first_order(user_id,order_id,created_at)
SELECT user_id, MIN(id), MIN(complete_time) FROM orders
WHERE order_type='MALL' AND paid_amount>0 AND complete_time IS NOT NULL AND deleted=0
GROUP BY user_id;

ALTER TABLE split_snapshot
    ADD COLUMN promotion_owner_user_id BIGINT UNSIGNED NULL,
    ADD COLUMN promotion_owner_subject_id BIGINT UNSIGNED NULL,
    ADD COLUMN promotion_rule_version BIGINT NULL,
    ADD COLUMN promotion_first_order TINYINT NULL,
    ADD COLUMN promotion_commission BIGINT NULL,
    ADD COLUMN promotion_region_reward BIGINT NULL,
    ADD COLUMN promotion_paid_amount BIGINT NULL,
    ADD COLUMN promotion_completed_date DATE NULL,
    ADD KEY idx_promotion_day (promotion_completed_date);

CREATE TABLE IF NOT EXISTS promotion_refund_posting (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    order_id BIGINT UNSIGNED NOT NULL,
    commission_refund BIGINT NOT NULL DEFAULT 0,
    region_refund BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 冻结已提交的渠道分账请求，供超时后的查单对账。
ALTER TABLE settlement_record ADD COLUMN divide_requested_amount BIGINT NULL;
ALTER TABLE settlement_record ADD COLUMN divide_receiver_no VARCHAR(64) NULL;
ALTER TABLE settlement_record ADD COLUMN divide_merchant_no VARCHAR(64) NULL;

CREATE TABLE IF NOT EXISTS promotion_withdrawal_request (
    user_id BIGINT UNSIGNED NOT NULL, client_request_id VARCHAR(64) NOT NULL,
    amount BIGINT NOT NULL, withdrawal_id BIGINT UNSIGNED NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(user_id,client_request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS promotion_purchase_refund (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY, order_no VARCHAR(64) NOT NULL,
    amount BIGINT NOT NULL, status VARCHAR(16) NOT NULL,
    reason VARCHAR(255) NULL, create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_promotion_purchase_refund (order_no,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS promotion_purchase_finance (
    order_no VARCHAR(64) NOT NULL PRIMARY KEY,
    amount BIGINT NOT NULL, income_posted TINYINT NOT NULL DEFAULT 0,
    refund_posted TINYINT NOT NULL DEFAULT 0,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS promotion_dividend_batch (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    stat_date DATE NOT NULL, paid_amount BIGINT NOT NULL DEFAULT 0,
    platform_amount BIGINT NOT NULL DEFAULT 0, base_amount BIGINT NOT NULL DEFAULT 0,
    total_amount BIGINT NOT NULL DEFAULT 0, status VARCHAR(16) NOT NULL,
    rule_version BIGINT NOT NULL, platform_min_bps INT NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_promotion_day (stat_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS promotion_dividend_adjustment (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    batch_id BIGINT UNSIGNED NOT NULL, detail_id BIGINT UNSIGNED NOT NULL,
    previous_performance BIGINT NOT NULL, performance BIGINT NOT NULL,
    previous_amount BIGINT NOT NULL, amount BIGINT NOT NULL, change_amount BIGINT NOT NULL,
    wx_amount BIGINT NOT NULL DEFAULT 0, yeepay_amount BIGINT NOT NULL DEFAULT 0, other_amount BIGINT NOT NULL DEFAULT 0,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_promotion_adjustment_detail (detail_id,id), KEY idx_promotion_adjustment_batch (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS promotion_dividend_detail (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    batch_id BIGINT UNSIGNED NOT NULL, user_id BIGINT UNSIGNED NOT NULL,
    subject_id BIGINT UNSIGNED NOT NULL, tier VARCHAR(32) NOT NULL,
    rate_bps INT NOT NULL, performance BIGINT NOT NULL, amount BIGINT NOT NULL,
    wx_amount BIGINT NOT NULL DEFAULT 0, yeepay_amount BIGINT NOT NULL DEFAULT 0, other_amount BIGINT NOT NULL DEFAULT 0,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_promotion_day_user (batch_id,user_id), KEY idx_promotion_detail_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
