-- 等级开通费真实交易与退款凭证持久化，失败任务公平退避。
ALTER TABLE promotion_purchase_finance ADD COLUMN transaction_id VARCHAR(128) NULL;
ALTER TABLE promotion_purchase_finance ADD COLUMN refund_no VARCHAR(64) NULL;
ALTER TABLE promotion_purchase_finance ADD COLUMN review_reason VARCHAR(255) NULL;
ALTER TABLE promotion_purchase_finance ADD COLUMN next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP;
CREATE INDEX idx_promotion_purchase_finance_retry ON promotion_purchase_finance(next_retry_at,order_no);
