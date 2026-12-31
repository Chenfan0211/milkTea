-- 新余额分账请求固化已核证的单笔外扣手续费上限；历史未知记录保持 NULL，按原请求查证。
ALTER TABLE promotion_dividend_fund_request ADD COLUMN fee_budget_fen BIGINT NULL;
