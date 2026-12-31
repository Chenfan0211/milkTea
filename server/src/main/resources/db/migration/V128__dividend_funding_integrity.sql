-- 日分红权益版本和结算任务调度。保留历史批次、原渠道请求号及费用凭证。
ALTER TABLE promotion_dividend_batch ADD COLUMN target_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE promotion_dividend_batch ADD COLUMN next_settle_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE promotion_dividend_detail ADD COLUMN fund_next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE promotion_dividend_detail ADD COLUMN pending_credit_fen BIGINT NOT NULL DEFAULT 0;
ALTER TABLE promotion_dividend_adjustment ADD COLUMN target_revision BIGINT NOT NULL DEFAULT 0;

ALTER TABLE promotion_dividend_fund_request ADD COLUMN target_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN fee_next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN claim_token VARCHAR(64) NULL;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN lease_until DATETIME NULL;
ALTER TABLE promotion_dividend_fund_request ADD COLUMN manual_check_requested TINYINT NOT NULL DEFAULT 0;
-- REVIEW 保留所有历史异常证据，并由明细级领取逻辑统一阻断。待提交与在途请求只允许一笔。
-- 如生产存在重复在途请求，唯一索引迁移将失败，必须核证原请求而不可自动删除任一流水。
ALTER TABLE promotion_dividend_fund_request ADD COLUMN inflight_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status IN ('READY','PROCESSING') THEN 1 ELSE NULL END);
CREATE UNIQUE INDEX uk_dividend_detail_inflight ON promotion_dividend_fund_request(detail_id,inflight_slot);
CREATE INDEX idx_dividend_detail_retry ON promotion_dividend_detail(fund_next_retry_at,id);
CREATE INDEX idx_dividend_batch_retry ON promotion_dividend_batch(next_settle_at,stat_date);
CREATE INDEX idx_dividend_request_retry ON promotion_dividend_fund_request(status,next_retry_at,id);
CREATE INDEX idx_dividend_fee_retry ON promotion_dividend_fund_request(fee_posted,fee_next_retry_at,id);
