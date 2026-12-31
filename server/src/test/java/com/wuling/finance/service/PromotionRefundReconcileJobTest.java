package com.wuling.finance.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.mq.event.OrderRefundedEvent;
import com.wuling.common.mq.MqConstants;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PromotionRefundReconcileJobTest {
    @Test
    void ordinaryStoredValueMallAfterSaleReplaysExactSupplierShares() throws Exception {
        var jdbc=mock(JdbcTemplate.class);
        var ledger=mock(LedgerService.class);
        var mapper=new ObjectMapper();
        var event=new OrderRefundedEvent();
        event.setOrderNo("M1");
        event.setRefundNo("R1");
        event.setRefundRatio(2500);
        event.setSubjectRefundAmounts(Map.of(9L,120L));
        event.setPlatformCommissionRefund(30L);
        event.setPlatformBonusRefund(50L);
        task(jdbc,"M1","R1",List.of(mapper.writeValueAsString(event)));
        new PromotionRefundReconcileJob(jdbc,ledger,mapper).reconcile();
        verify(ledger).reverseMallAfterSale("M1","R1",2500,Map.of(9L,120L),30L,50L,0L,0L);
        verify(ledger,never()).reverseForOrder(anyString(),anyString(),anyInt());
    }

    @Test
    void legacyFullRefundWithoutRatioIsReplayedAsFullRefund() throws Exception {
        var jdbc=mock(JdbcTemplate.class);
        var ledger=mock(LedgerService.class);
        var mapper=new ObjectMapper();
        var event=new OrderRefundedEvent();
        event.setOrderNo("M2");event.setRefundNo("R2");
        task(jdbc,"M2","R2",List.of(mapper.writeValueAsString(event)));
        new PromotionRefundReconcileJob(jdbc,ledger,mapper).reconcile();
        verify(ledger).reverseForOrder("M2","R2",10000);
    }

    @Test
    void conflictingCommittedEventsDoNotPickAnArbitraryRefundAllocation() {
        var jdbc=mock(JdbcTemplate.class);
        var ledger=mock(LedgerService.class);
        task(jdbc,"M3","R3",List.of("{\"orderNo\":\"M3\",\"refundNo\":\"R3\",\"subjectRefundAmounts\":{\"1\":100}}",
                "{\"orderNo\":\"M3\",\"refundNo\":\"R3\",\"subjectRefundAmounts\":{\"2\":100}}"));
        new PromotionRefundReconcileJob(jdbc,ledger,new ObjectMapper()).reconcile();
        verifyNoInteractions(ledger);
        verify(jdbc).update(contains("set last_error"),eq("退款目标补偿待核对"),eq("R3"));
    }

    private static void task(JdbcTemplate jdbc,String orderNo,String refundNo,List<String> payloads) {
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of("order_no",orderNo,"order_id",1L,"amount",200L,"refund_no",refundNo,"attempt_count",0)));
        when(jdbc.queryForList(anyString(),eq(String.class),eq(orderNo),eq(MqConstants.FINANCE_REVERSE_ROUTING_KEY))).thenReturn(payloads);
        when(jdbc.update(contains("set attempt_count"),any(java.time.LocalDateTime.class),eq(refundNo))).thenReturn(1);
        when(jdbc.queryForObject(anyString(),eq(Long.class),eq(refundNo),eq(refundNo))).thenReturn(1L);
    }
}
