package com.wuling.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wuling.trade.entity.Payment;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;

public interface PaymentMapper extends BaseMapper<Payment> {
    @Select("SELECT * FROM payment WHERE order_no=#{orderNo} AND biz_type='ORDER' AND deleted=0 "
            + "ORDER BY CASE WHEN standard_status IN ('PAID','REFUNDING','REFUNDED') THEN 0 ELSE 1 END, id DESC LIMIT 1 FOR UPDATE")
    Payment selectCanonicalOrderPayment(@Param("orderNo") String orderNo);

    @Select("SELECT * FROM payment WHERE biz_type IN ('ORDER','STORED_VALUE','PROMOTION','GIFT_CARD') AND channel IN ('WXPAY','YEEPAY') AND standard_status='PAYING' "
            + "AND deleted=0 AND id>#{afterId} ORDER BY id ASC LIMIT #{limit}")
    List<Payment> selectPayingBatch(@Param("afterId") long afterId, @Param("limit") int limit);

    @Select("SELECT * FROM payment WHERE UPPER(channel) IN ('WXPAY','YEEPAY') AND deleted=0 AND amount>0 "
            + "AND ((standard_status='PAID' AND (fund_merchant_no IS NULL OR fund_merchant_no='')) "
            + "OR (biz_type='ORDER' AND standard_status='SUCCESS')) "
            + "AND order_no IS NOT NULL AND order_no<>'' AND transaction_id IS NOT NULL AND transaction_id<>'' "
            + "AND id>#{afterId} ORDER BY id ASC LIMIT #{limit}")
    List<Payment> selectHistoricalPaidWithoutMerchant(@Param("afterId") long afterId, @Param("limit") int limit);

    @Update("UPDATE payment SET fund_merchant_no=#{merchantNo} WHERE id=#{payment.id} AND deleted=0 AND standard_status='PAID' "
            + "AND (fund_merchant_no IS NULL OR fund_merchant_no='') AND channel=#{payment.channel} "
            + "AND order_no=#{payment.orderNo} AND transaction_id=#{payment.transactionId} AND amount=#{payment.amount} "
            + "AND (payer_openid=#{payment.payerOpenid} OR (payer_openid IS NULL AND #{payment.payerOpenid} IS NULL))")
    int backfillHistoricalMerchant(@Param("payment") Payment payment, @Param("merchantNo") String merchantNo);

    /** 旧 SUCCESS 只在原业务单已付且没有退款/重复支付冲突时规范化，保留原历史时间和资金事实。 */
    @Update("UPDATE payment p JOIN orders o ON BINARY o.order_no=BINARY p.order_no AND (p.order_id IS NULL OR p.order_id=o.id) "
            + "LEFT JOIN payment other_payment ON other_payment.deleted=0 AND BINARY other_payment.order_no=BINARY p.order_no AND other_payment.id<>p.id "
            + "AND other_payment.standard_status IN ('SUCCESS','PAID','REFUNDING','REFUNDED') "
            + "LEFT JOIN refund r ON r.deleted=0 AND BINARY r.order_no=BINARY p.order_no "
            + "AND (r.status IS NULL OR r.status<>'FAILED' OR r.dispatch_state IS NULL OR r.dispatch_state<>'VERIFIED_FAILED') "
            + "LEFT JOIN refund_dispatch_history h ON BINARY h.order_no=BINARY p.order_no AND h.review_status='CONFLICT' "
            + "SET p.channel=#{channel},p.standard_status='PAID',p.fund_merchant_no=#{merchantNo},p.update_time=p.update_time "
            + "WHERE p.id=#{payment.id} AND p.deleted=0 AND p.biz_type='ORDER' AND BINARY p.standard_status='SUCCESS' "
            + "AND BINARY p.channel=BINARY #{payment.channel} AND BINARY p.order_no=BINARY #{payment.orderNo} "
            + "AND BINARY p.transaction_id=BINARY #{payment.transactionId} AND p.amount=#{payment.amount} "
            + "AND p.order_id <=> #{payment.orderId} AND BINARY p.payer_openid <=> BINARY #{payment.payerOpenid} "
            + "AND BINARY p.fund_merchant_no <=> BINARY #{payment.fundMerchantNo} "
            + "AND o.deleted=0 AND o.pay_status='PAID' AND o.status IN ('PAID','SHIPPED','COMPLETED') "
            + "AND o.paid_amount=p.amount AND UPPER(o.pay_channel)=#{channel} "
            + "AND (o.refund_status IS NULL OR o.refund_status='' OR o.refund_status='FAILED') "
            + "AND other_payment.id IS NULL AND r.id IS NULL AND h.refund_no IS NULL")
    int normalizeLegacyPaidEvidence(@Param("payment") Payment payment, @Param("channel") String channel,
                                    @Param("merchantNo") String merchantNo);

    @Select("SELECT * FROM payment WHERE id=#{id} AND deleted=0 FOR UPDATE")
    Payment selectByIdForUpdate(@Param("id") Long id);

    @Update("UPDATE payment SET standard_status='CLOSED',third_status='SUPERSEDED',update_time=NOW() "
            + "WHERE order_no=#{orderNo} AND biz_type='ORDER' AND id<>#{canonicalId} AND deleted=0 "
            + "AND standard_status IN ('PAYING','FAILED')")
    int closeSupersededAttempts(@Param("orderNo") String orderNo, @Param("canonicalId") Long canonicalId);
}
