-- 所有新普通订单退款使用独立幂等目标，兼容此前已记录的储值退款。
ALTER TABLE funding_hardening_cutover ADD COLUMN order_refund_effective_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE TABLE fund_order_refund_target (
    refund_no VARCHAR(64) NOT NULL PRIMARY KEY,
    order_id BIGINT UNSIGNED NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_fund_order_refund_target_order (order_id,refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO fund_order_refund_target(refund_no,order_id,create_time)
SELECT refund_no,order_id,create_time FROM stored_value_refund_target;

-- 現有已归还金额的历史事件保留，异常反转时单独记录待核证金额。
ALTER TABLE fund_recovery ADD COLUMN channel_review_amount BIGINT NOT NULL DEFAULT 0;

-- 人工本地追偿同一凭证不可跨义务重复使用。
CREATE TABLE fund_manual_recovery_proof (
    proof_no VARCHAR(128) NOT NULL PRIMARY KEY,
    recovery_no VARCHAR(128) NOT NULL,
    amount BIGINT NOT NULL,
    operator_id BIGINT NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO fund_manual_recovery_proof(proof_no,recovery_no,amount,operator_id,create_time)
SELECT proof_no,recovery_no,amount,operator_id,create_time FROM fund_recovery_event
WHERE event_type='MANUAL_RECOVERY' AND proof_no IS NOT NULL AND operator_id IS NOT NULL;

ALTER TABLE funding_subsidy ADD COLUMN cancelled_by BIGINT NULL;
ALTER TABLE funding_subsidy ADD COLUMN cancel_reason VARCHAR(255) NULL;
ALTER TABLE funding_subsidy ADD COLUMN cancel_time DATETIME NULL;
