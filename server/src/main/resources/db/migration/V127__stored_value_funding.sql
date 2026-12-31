-- 充值本金来源批次、消费逐笔归属和退款恢复。上线前旧余额不推定支付渠道。
CREATE TABLE stored_value_funding_lot (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    source_no VARCHAR(128) NOT NULL,
    source_channel VARCHAR(16) NOT NULL,
    transaction_id VARCHAR(128) NULL,
    merchant_no VARCHAR(64) NULL,
    amount BIGINT NOT NULL,
    remaining_amount BIGINT NOT NULL,
    return_epoch BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_sv_fund_source (source_no),
    KEY idx_sv_fund_user (user_id,id),
    KEY idx_sv_fund_channel (source_channel,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE stored_value_funding_use (
    id BIGINT NOT NULL AUTO_INCREMENT,
    pay_txn_id BIGINT NOT NULL,
    lot_id BIGINT NOT NULL,
    amount BIGINT NOT NULL,
    returned_amount BIGINT NOT NULL DEFAULT 0,
    lot_epoch BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_sv_fund_pay_lot (pay_txn_id,lot_id),
    KEY idx_sv_fund_lot (lot_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE stored_value_funding_return (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_txn_id BIGINT NOT NULL,
    use_id BIGINT NOT NULL,
    amount BIGINT NOT NULL,
    source_epoch BIGINT NOT NULL DEFAULT 0,
    released TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_sv_fund_return (refund_txn_id,use_id),
    KEY idx_sv_fund_return_use (use_id,released)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 易宝延迟清算充值先收拢到平台商实际余额；清算通知可先于支付回调。
CREATE TABLE stored_value_recharge_collect (
    source_no VARCHAR(128) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    request_no VARCHAR(64) NULL,
    merchant_no VARCHAR(64) NULL,
    amount BIGINT NULL,
    channel_no VARCHAR(128) NULL,
    detail_no VARCHAR(128) NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (source_no),
    UNIQUE KEY uk_sv_collect_request (request_no),
    KEY idx_sv_collect_status (status,updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 每次易宝余额划转或退回保留原始请求和原始分账凭证。不可覆盖历史操作。
CREATE TABLE stored_value_fund_transfer (
    id BIGINT NOT NULL AUTO_INCREMENT,
    settlement_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    subject_id BIGINT NOT NULL,
    request_no VARCHAR(64) NOT NULL,
    parent_merchant_no VARCHAR(64) NOT NULL,
    merchant_no VARCHAR(64) NOT NULL,
    receiver_no VARCHAR(64) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    original_id BIGINT NULL,
    amount BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    channel_no VARCHAR(128) NULL,
    detail_no VARCHAR(128) NULL,
    error_message VARCHAR(255) NULL,
    debited_amount BIGINT NULL,
    credited_amount BIGINT NULL,
    fee_amount BIGINT NULL,
    fee_posted TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_sv_transfer_request (request_no),
    KEY idx_sv_transfer_settlement (settlement_id,id),
    KEY idx_sv_transfer_order (order_id,id),
    KEY idx_sv_transfer_subject (subject_id,status),
    KEY idx_sv_transfer_original (original_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
