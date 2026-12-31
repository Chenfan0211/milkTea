-- 真实余额划转发起前固化核证手续费上限，历史未知费用保持待核证。
ALTER TABLE stored_value_fund_transfer ADD COLUMN fee_budget_fen BIGINT NULL;
ALTER TABLE stored_value_fund_transfer ADD COLUMN fee_next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
CREATE INDEX idx_sv_transfer_fee_retry ON stored_value_fund_transfer (fee_posted,fee_next_retry_at,id);
