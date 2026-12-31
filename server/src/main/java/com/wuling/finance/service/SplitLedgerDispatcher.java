package com.wuling.finance.service;

import com.wuling.common.mq.event.OrderVerifiedEvent;
import com.wuling.finance.entity.SplitRule;
import com.wuling.finance.entity.SplitSnapshot;

import java.time.LocalDate;
import java.util.List;

/** 消费和原出站事件补偿共享同一个本地记账入口。 */
public final class SplitLedgerDispatcher {
    private SplitLedgerDispatcher() { }

    public static SplitSnapshot apply(LedgerService ledger,OrderVerifiedEvent event) {
        if (event.getOrderId()==null || event.getOrderNo()==null || event.getOrderNo().isBlank()
                || event.getPaidAmount()==null || event.getPaidAmount()<0 || event.getItemCount()==null || event.getItemCount()<0) {
            throw new IllegalArgumentException("原核销分账事件缺少有效订单及金额");
        }
        List<OrderVerifiedEvent.Line> source=event.getLines()==null?List.of():event.getLines();
        if (event.getPaidAmount()>0 && source.isEmpty() || source.stream().anyMatch(l->l==null || l.getSupplierSubjectId()==null || l.getAmount()==null
                || l.getQuantity()!=null && l.getQuantity()<=0 || l.getCostPrice()!=null && l.getCostPrice()<0 || l.getPlatformCommission()!=null && l.getPlatformCommission()<0)) {
            throw new IllegalArgumentException("原分账事件缺少完整商品资金份额");
        }
        long quantity=source.stream().mapToLong(l->l.getQuantity()==null?1:l.getQuantity()).sum();
        if (quantity!=event.getItemCount()) throw new IllegalArgumentException("原分账事件商品件数不守恒");
        List<SplitCalculator.LineItem> lines=source.stream()
                .map(l->new SplitCalculator.LineItem(l.getSupplierSubjectId(),l.getAmount(),l.getPlatformCommission(),l.getCostPrice(),l.getQuantity(),
                        l.getDistributionCommission()==null?0L:l.getDistributionCommission())).toList();
        SplitRule rule=null;
        if (event.getSplitRuleSnapshot()!=null) {
            var saved=event.getSplitRuleSnapshot();
            rule=new SplitRule();
            rule.setId(saved.getRuleId());rule.setStatus("enabled");
            rule.setStoreRatio(saved.getStoreRatio());rule.setChannelRatio(saved.getChannelRatio());
            rule.setInvestorRatio(saved.getInvestorRatio());rule.setInvestorThresholdAmount(saved.getInvestorThresholdAmount());
            rule.setInvestorRatioAfter(saved.getInvestorRatioAfter());
        }
        long commission=event.getPlatformCommission()==null?0L:event.getPlatformCommission();
        if (event.getPromotionSnapshot()!=null) {
            return ledger.executeSplit(event.getOrderId(),event.getOrderNo(),event.getPaidAmount(),event.getItemCount(),
                    event.getStoreSubjectId(),event.getChannelSubjectId(),event.getFirstProductId(),event.getSplitRuleId(),rule,
                    commission,lines,true,null,event.getPromotionSnapshot(),Boolean.TRUE.equals(event.getPromotionFirstOrder()),
                    LocalDate.parse(event.getPromotionCompletedDate()));
        }
        return ledger.executeSplit(event.getOrderId(),event.getOrderNo(),event.getPaidAmount(),event.getItemCount(),
                event.getStoreSubjectId(),event.getChannelSubjectId(),event.getFirstProductId(),event.getSplitRuleId(),rule,
                commission,lines,Boolean.TRUE.equals(event.getMallOrder()),event.getLeaderSubjectId());
    }
}
