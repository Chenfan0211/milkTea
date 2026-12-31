package com.wuling.finance.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.LocalDateTime;
import java.util.Objects;

import java.util.Map;

/** 等级开通费用的独立平台台账，不进入商城分账或日分红池。 */
@Service
public class PromotionPurchaseFinanceService {
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private FundRecoveryService recoveries;

    public PromotionPurchaseFinanceService(JdbcTemplate jdbc, LedgerService ledger) {
        this.jdbc=jdbc; this.ledger=ledger;
    }

    @Autowired
    void setRecoveries(FundRecoveryService recoveries) { this.recoveries=recoveries; }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public void sync(String orderNo) {
        var orders=jdbc.queryForList("select amount,pay_status,transaction_id,pay_channel,refund_no from promotion_purchase where order_no=?",orderNo);
        if(orders.isEmpty()) return;
        var order=orders.get(0);
        String status=String.valueOf(order.get("pay_status"));
        boolean paidStatus=java.util.Set.of("PAID","REFUNDING","REFUNDED").contains(status);
        if(!paidStatus && jdbc.queryForList("select order_no from promotion_purchase_finance where order_no=?",orderNo).isEmpty()) return;
        long amount=((Number)order.get("amount")).longValue();
        Long platform=jdbc.queryForObject("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1",Long.class);
        if(platform==null) throw new IllegalStateException("平台主体不存在");
        ledger.ensureAccount(platform);
        // 与其他资金写入统一平台账户先锁，真实退款的待追偿同时占用该池。
        if(jdbc.queryForList("select subject_id from subject_account where subject_id=? and deleted=0 for update",Long.class,platform).isEmpty()) throw new IllegalStateException("平台资金账户不存在");
        jdbc.update("insert ignore into promotion_purchase_finance(order_no,amount) values(?,?)",orderNo,amount);
        Map<String,Object> record=jdbc.queryForMap("select * from promotion_purchase_finance where order_no=? for update",orderNo);
        String transaction=Objects.toString(order.get("transaction_id"),""), refundNo=Objects.toString(order.get("refund_no"),"");
        if(!paidStatus || amount<=0L || transaction.isBlank() || ((Number)record.get("amount")).longValue()!=amount
                || record.get("transaction_id")!=null && !transaction.equals(record.get("transaction_id"))
                || flag(record.get("refund_posted")) && (!"REFUNDED".equals(status) || record.get("refund_no")!=null && !refundNo.equals(record.get("refund_no")))) {
            review(orderNo,"等级开通费原金额、支付或退款终态凭证冲突");
            return;
        }
        // 等级实际支付由 trade-service 持久化；远程通知可能先于本地支付事务提交，不能凭等级状态单独记收入。
        var payments=jdbc.queryForList("select transaction_id,amount,channel,fund_merchant_no,standard_status from payment where order_no=? and biz_type='PROMOTION' and biz_no=? and deleted=0 and standard_status in ('PAID','REFUNDING','REFUNDED')",orderNo,orderNo);
        if(payments.size()!=1 || !transaction.equals(payments.get(0).get("transaction_id"))
                || amount!=((Number)payments.get(0).get("amount")).longValue()
                || !java.util.Set.of("WXPAY","YEEPAY").contains(Objects.toString(payments.get(0).get("channel"),"").toUpperCase(java.util.Locale.ROOT))
                || !(payments.get(0).get("fund_merchant_no") instanceof String merchant) || merchant.isBlank()
                || record.get("payment_channel")!=null && !record.get("payment_channel").equals(payments.get(0).get("channel"))
                || record.get("payer_merchant_no")!=null && !merchant.equals(record.get("payer_merchant_no"))) {
            review(orderNo,"等待唯一金额、通道及原交易号匹配的已支付凭证");
            return;
        }
        if(!flag(record.get("income_posted"))) {
            post(platform,orderNo,amount,"INCOME","等级开通费");
            jdbc.update("update promotion_purchase_finance set income_posted=1 where order_no=?",orderNo);
        }
        // 业务 pay_channel 可能是 WECHAT 小程序场景；实际收款通道及商编由已支付记录决定，而不是用户选择的方式别名。
        jdbc.update("update promotion_purchase_finance set transaction_id=?,payment_channel=?,payer_merchant_no=? where order_no=?",transaction,payments.get(0).get("channel"),merchant,orderNo);
        if("REFUNDED".equals(status)) {
            var refunds=jdbc.queryForList("select refund_no,amount from promotion_purchase_refund where order_no=? and status='SUCCESS'",orderNo);
            if(refundNo.isBlank() || refunds.size()!=1 || !refundNo.equals(refunds.get(0).get("refund_no"))
                    || amount!=((Number)refunds.get(0).get("amount")).longValue() || !"REFUNDED".equals(payments.get(0).get("standard_status"))) {
                review(orderNo,"等待已确认的原等级退款流水及金额凭证");
                return;
            }
            if(!flag(record.get("refund_posted"))) {
                Long available=jdbc.queryForObject("select available_balance from subject_account where subject_id=? and deleted=0",Long.class,platform);
                long recovered=Math.min(amount,Math.max(0L,available==null?0L:available));
                if(recovered>0) post(platform,orderNo,-recovered,"REFUND","等级开通费退款实际扣回");
                if(recoveries!=null) recoveries.recordPromotionPurchaseRecovery("PROMOTION_PURCHASE:"+orderNo,orderNo,platform,amount,recovered);
                else if(recovered<amount) throw new IllegalStateException("退款待追偿服务未配置");
            }
            // refund_posted 表示真实退款已按实扣及待追偿义务一次性入账，并保存原退款单号。
            jdbc.update("update promotion_purchase_finance set refund_posted=1,refund_no=? where order_no=?",refundNo,orderNo);
        }
        jdbc.update("update promotion_purchase_finance set review_reason=null,next_retry_at=? where order_no=?",LocalDateTime.now().plusDays(1),orderNo);
    }

    private void review(String orderNo,String reason) {
        jdbc.update("update promotion_purchase_finance set review_reason=?,next_retry_at=? where order_no=?",reason,LocalDateTime.now().plusMinutes(5),orderNo);
    }

    private boolean flag(Object value) { return Boolean.TRUE.equals(value) || value instanceof Number n && n.intValue()!=0; }

    private void post(Long platform,String orderNo,long amount,String type,String remark) {
        if(platform==null)throw new IllegalStateException("平台主体不存在");
        ledger.post(new LedgerService.Posting(platform,"PLATFORM",type,amount,LedgerService.BUCKET_AVAILABLE,
                null,orderNo,null,"PROMOTION_LEVEL_FEE",orderNo,LedgerService.SETTLE_SETTLED,remark));
    }
}
