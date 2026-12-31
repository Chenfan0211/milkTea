-- 原扣款及补偿流水保持不变；迟到的支付请求必须携带订单当前的资金尝试版本。
ALTER TABLE balance_pay_intent ADD COLUMN attempt_epoch BIGINT NOT NULL DEFAULT 1;
ALTER TABLE balance_pay_intent ADD COLUMN review_reason VARCHAR(255) NULL;
ALTER TABLE stored_value_txn ADD COLUMN intent_epoch BIGINT NOT NULL DEFAULT 1;
ALTER TABLE stored_value_txn ADD COLUMN pay_fenced TINYINT NOT NULL DEFAULT 0;

-- 历史已经实际退款的 PAY 不再允许被幂等重放解释为可以交付新的订单。
UPDATE stored_value_txn SET pay_fenced=1
WHERE operation_type='PAY' AND status='SUCCESS' AND biz_no IN (
    SELECT CONCAT('PAY:',SUBSTRING(c.biz_no,6)) FROM (
        SELECT biz_no FROM stored_value_txn WHERE biz_no LIKE 'COMP:%' AND operation_type='REFUND' AND status='SUCCESS' GROUP BY biz_no
    ) c
);

-- 历史 NO_DEBIT 仅来源于一次普通查询，尚未关闭营销端迟到请求；重新进补偿任务完成栅栏。
UPDATE balance_pay_intent SET status='PENDING' WHERE status='NO_DEBIT' AND deleted=0;
