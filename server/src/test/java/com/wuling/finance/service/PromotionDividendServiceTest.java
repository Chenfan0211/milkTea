package com.wuling.finance.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class PromotionDividendServiceTest {
    @Test void tiersAllocateIndependentlyAndUsePerformance() {
        var p1=new PromotionDividendService.Participant(1,11,"PRINCIPAL",500,3000);
        var p2=new PromotionDividendService.Participant(2,12,"PRINCIPAL",500,1000);
        var p3=new PromotionDividendService.Participant(3,13,"PARTNER_COUNTY",100,100);
        var p4=new PromotionDividendService.Participant(4,14,"AMBASSADOR",300,0);
        Map<Long,Long> result=PromotionDividendService.allocate(20000,List.of(p1,p2,p3,p4)).stream()
                .collect(Collectors.toMap(a->a.participant().userId(),a->a.amount()));
        assertEquals(Map.of(1L,750L,2L,250L,3L,200L),result);
    }

    @Test void remainderIsAllocatedToOneRecipientDeterministically() {
        var p1=new PromotionDividendService.Participant(9,11,"T",500,1);
        var p2=new PromotionDividendService.Participant(3,12,"T",500,1);
        var p3=new PromotionDividendService.Participant(4,13,"T",500,1);
        var result=PromotionDividendService.allocate(100,List.of(p1,p2,p3));
        assertEquals(5,result.stream().mapToLong(PromotionDividendService.Allocation::amount).sum());
        assertEquals(2,result.stream().filter(a->a.participant().userId()==3).findFirst().orElseThrow().amount());
    }

    @Test void dividendKeepsCollectionChannelsSeparate() {
        assertEquals(new PromotionDividendService.ChannelAmounts(60,30,10),
                PromotionDividendService.channelAmounts(100,600,300,100));
        var amount=PromotionDividendService.channelAmounts(3,1,1,0);
        assertEquals(3, amount.wx()+amount.yeepay()+amount.other());
        assertEquals(0,amount.other());
    }

    @Test void perUserRoundingDoesNotOverspendAnyChannelPool() {
        var result=PromotionDividendService.allocateChannels(Map.of(3L,1L,1L,1L,2L,1L),1,1,0);
        assertEquals(new PromotionDividendService.ChannelAmounts(1,0,0),result.get(1L));
        assertEquals(new PromotionDividendService.ChannelAmounts(0,1,0),result.get(2L));
        assertEquals(new PromotionDividendService.ChannelAmounts(0,0,1),result.get(3L));
        assertEquals(1L,result.values().stream().mapToLong(PromotionDividendService.ChannelAmounts::wx).sum());
        assertEquals(1L,result.values().stream().mapToLong(PromotionDividendService.ChannelAmounts::yeepay).sum());
    }
}
