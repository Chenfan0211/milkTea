package com.wuling.finance.service;

import com.wuling.common.mq.event.OrderRefundedEvent;

/** 实时消费与退款补偿共享原事件中的精确分摊口径。 */
public final class RefundLedgerDispatcher {
    private RefundLedgerDispatcher() { }

    public static void apply(LedgerService ledger,OrderRefundedEvent event) {
        int ratio=event.getRefundRatio()==null?10000:event.getRefundRatio();
        if (event.getSubjectRefundAmounts()==null) {
            ledger.reverseForOrder(event.getOrderNo(),event.getRefundNo(),ratio);
        } else if (event.getPromotionCommissionRefund()!=null) {
            ledger.reverseMallAfterSale(event.getOrderNo(),event.getRefundNo(),ratio,event.getSubjectRefundAmounts(),
                    amount(event.getPlatformCommissionRefund()),amount(event.getPlatformBonusRefund()),
                    amount(event.getPlatformCommissionOriginal()),amount(event.getPlatformBonusOriginal()),
                    event.getPromotionCommissionRefund(),amount(event.getPromotionRegionRefund()));
        } else {
            ledger.reverseMallAfterSale(event.getOrderNo(),event.getRefundNo(),ratio,event.getSubjectRefundAmounts(),
                    amount(event.getPlatformCommissionRefund()),amount(event.getPlatformBonusRefund()),
                    amount(event.getPlatformCommissionOriginal()),amount(event.getPlatformBonusOriginal()));
        }
    }

    private static long amount(Long value) { return value==null?0L:value; }
}
