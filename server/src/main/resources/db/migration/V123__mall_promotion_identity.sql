-- 商城推广归属、档位规则及个人收益主体。旧团长关系与订单保持历史可读。
ALTER TABLE app_user
    ADD COLUMN invite_code VARCHAR(24) NULL,
    ADD COLUMN promoter_level VARCHAR(16) NOT NULL DEFAULT 'TOURIST',
    ADD UNIQUE KEY uk_app_user_invite_code (invite_code);

CREATE TABLE promotion_rule_state (
    id INT NOT NULL,
    rule_version BIGINT NOT NULL,
    platform_min_bps INT NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO promotion_rule_state (id, rule_version, platform_min_bps) VALUES (1, 1, 500);

CREATE TABLE promotion_rule (
    identity VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    first_rate_bps INT NOT NULL DEFAULT 0,
    repeat_rate_bps INT NOT NULL DEFAULT 0,
    region_reward BIGINT NOT NULL DEFAULT 0,
    dividend_rate_bps INT NOT NULL DEFAULT 0,
    price BIGINT NOT NULL DEFAULT 0,
    discount_bps INT NOT NULL DEFAULT 10000,
    PRIMARY KEY (identity)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO promotion_rule (identity,name,first_rate_bps,repeat_rate_bps,region_reward,dividend_rate_bps,price)
VALUES ('STORE_IN_STORE','门店·店中店',1500,500,0,0,0),
       ('STORE_STANDARD','门店·标准/移动/综合店',2000,500,0,0,0),
       ('PARTNER_COUNTY','县级合伙人',2000,200,50,100,0),
       ('PARTNER_DISTRICT','区级合伙人',2000,300,40,200,0),
       ('PARTNER_CITY','市级合伙人',2000,400,30,300,0),
       ('PARTNER_PROVINCE','省级合伙人',2000,500,20,400,0),
       ('TOURIST','游客',0,0,0,0,0),
       ('VIP','VIP',1000,200,0,0,19800),
       ('AMBASSADOR','推广大使',1500,300,0,300,198000),
       ('PRINCIPAL','主理人',2000,500,0,500,498000),
       ('NONE','无归属',0,0,0,0,0);

CREATE TABLE promotion_rule_history (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    rule_version BIGINT NOT NULL,
    identity VARCHAR(32) NOT NULL,
    old_value TEXT NOT NULL,
    new_value TEXT NOT NULL,
    operator VARCHAR(64) NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_promotion_rule_history_version (rule_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Retain complete rule versions so a delayed daily job resolves the rule effective at day-end.
CREATE TABLE promotion_rule_version (
    rule_version BIGINT NOT NULL,
    platform_min_bps INT NOT NULL,
    effective_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (rule_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE promotion_rule_version_item (
    rule_version BIGINT NOT NULL,
    identity VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    first_rate_bps INT NOT NULL,
    repeat_rate_bps INT NOT NULL,
    region_reward BIGINT NOT NULL,
    dividend_rate_bps INT NOT NULL,
    price BIGINT NOT NULL,
    discount_bps INT NOT NULL,
    PRIMARY KEY (rule_version,identity)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO promotion_rule_version(rule_version,platform_min_bps,effective_at) VALUES (1,500,'1970-01-01 00:00:00');
INSERT INTO promotion_rule_version_item(identity,name,first_rate_bps,repeat_rate_bps,region_reward,dividend_rate_bps,price,discount_bps,rule_version)
SELECT identity,name,first_rate_bps,repeat_rate_bps,region_reward,dividend_rate_bps,price,discount_bps,1 FROM promotion_rule;

CREATE TABLE user_fan_relation (
    fan_user_id BIGINT UNSIGNED NOT NULL,
    parent_user_id BIGINT UNSIGNED NOT NULL,
    binding_source VARCHAR(16) NOT NULL,
    bound_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (fan_user_id),
    KEY idx_fan_parent (parent_user_id,bound_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE user_fan_relation_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    fan_user_id BIGINT UNSIGNED NOT NULL,
    old_parent_user_id BIGINT UNSIGNED NULL,
    parent_user_id BIGINT UNSIGNED NOT NULL,
    binding_source VARCHAR(16) NOT NULL,
    operator VARCHAR(64) NOT NULL,
    reason VARCHAR(255) NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_fan_relation_log_user (fan_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_store_tier (
    subject_id BIGINT UNSIGNED NOT NULL,
    identity VARCHAR(32) NOT NULL,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (subject_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_partner_tier (
    user_id BIGINT UNSIGNED NOT NULL,
    identity VARCHAR(32) NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id,identity)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_identity_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    owner_id BIGINT UNSIGNED NOT NULL,
    identity_type VARCHAR(16) NOT NULL,
    old_value VARCHAR(255) NOT NULL,
    new_value VARCHAR(255) NOT NULL,
    operator VARCHAR(64) NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_promotion_identity_log (identity_type,owner_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_subject (
    user_id BIGINT UNSIGNED NOT NULL,
    subject_id BIGINT UNSIGNED NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id),
    UNIQUE KEY uk_promotion_subject (subject_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_level_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id BIGINT UNSIGNED NOT NULL,
    old_level VARCHAR(16) NOT NULL,
    new_level VARCHAR(16) NOT NULL,
    source VARCHAR(16) NOT NULL,
    order_no VARCHAR(64) NULL,
    operator VARCHAR(64) NOT NULL,
    reason VARCHAR(255) NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_promotion_level_log_user (user_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_purchase (
    order_no VARCHAR(64) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    client_request_id VARCHAR(64) NOT NULL,
    previous_level VARCHAR(16) NOT NULL,
    target_level VARCHAR(16) NOT NULL,
    amount BIGINT NOT NULL,
    pay_channel VARCHAR(32) NOT NULL,
    pay_status VARCHAR(16) NOT NULL DEFAULT 'UNPAID',
    transaction_id VARCHAR(128) NULL,
    refund_no VARCHAR(64) NULL,
    paid_at DATETIME NULL,
    refunded_at DATETIME NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (order_no),
    UNIQUE KEY uk_promotion_purchase_request (user_id,client_request_id),
    UNIQUE KEY uk_promotion_purchase_transaction (transaction_id),
    UNIQUE KEY uk_promotion_purchase_refund (refund_no),
    KEY idx_promotion_purchase_user (user_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE promotion_qrcode (
    user_id BIGINT UNSIGNED NOT NULL,
    image_base64 MEDIUMTEXT NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

UPDATE sys_menu SET name = '推广管理' WHERE code = 'subject_leader' AND deleted = 0;
