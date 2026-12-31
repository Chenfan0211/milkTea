package com.wuling.finance.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.LocalDateTime;

@Component
public class PromotionPurchaseFinanceJob {
    private static final Logger log=LoggerFactory.getLogger(PromotionPurchaseFinanceJob.class);
    private final JdbcTemplate jdbc;
    private final PromotionPurchaseFinanceService finance;

    public PromotionPurchaseFinanceJob(JdbcTemplate jdbc,PromotionPurchaseFinanceService finance) {
        this.jdbc=jdbc;this.finance=finance;
    }

    @Scheduled(cron="0 */5 * * * *",zone="Asia/Shanghai")
    public void reconcile() {
        for(String orderNo:jdbc.queryForList("select p.order_no from promotion_purchase p left join promotion_purchase_finance f on f.order_no=p.order_no where "
                + "(f.order_no is null or f.next_retry_at<=current_timestamp or (f.review_reason is null and (f.payment_channel is null or f.payer_merchant_no is null or (p.pay_status='REFUNDED' and f.refund_posted=0)))) and ((p.pay_status in('PAID','REFUNDING','REFUNDED') and (f.order_no is null or f.income_posted=0 or f.transaction_id is null or f.payment_channel is null or f.payer_merchant_no is null or (p.pay_status='REFUNDED' and (f.refund_posted=0 or f.refund_no is null)))) "
                + "or f.review_reason is not null or (f.income_posted=1 and (p.pay_status not in('PAID','REFUNDING','REFUNDED') or p.transaction_id is null or f.transaction_id<>p.transaction_id or f.amount<>p.amount)) "
                + "or (f.refund_posted=1 and (p.pay_status<>'REFUNDED' or p.refund_no is null or f.refund_no<>p.refund_no)) or (f.income_posted=1 and f.next_retry_at<=current_timestamp)) "
                + "order by coalesce(f.next_retry_at,p.paid_at,p.create_time),p.order_no limit 200",String.class)) {
            try { finance.sync(orderNo); }
            catch(Exception e) {
                log.error("等级开通费独立台账待核对 orderNo={}",orderNo,e);
                jdbc.update("insert into promotion_purchase_finance(order_no,amount,next_retry_at,review_reason) select order_no,amount,?,? from promotion_purchase where order_no=? "
                        + "on duplicate key update next_retry_at=values(next_retry_at),review_reason=values(review_reason)",
                        LocalDateTime.now().plusMinutes(5),"等级开通费记账待重试："+e.getClass().getSimpleName(),orderNo);
            }
        }
    }
}
