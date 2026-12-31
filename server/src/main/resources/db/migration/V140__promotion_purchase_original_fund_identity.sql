-- 等级业务支付方式是小程序场景，真实资金渠道与出资商编依据唯一已支付交易独立固化。
ALTER TABLE promotion_purchase_finance ADD COLUMN payment_channel VARCHAR(32) NULL;
ALTER TABLE promotion_purchase_finance ADD COLUMN payer_merchant_no VARCHAR(128) NULL;
