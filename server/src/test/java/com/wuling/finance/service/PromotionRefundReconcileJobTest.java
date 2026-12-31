package com.wuling.finance.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.mq.event.OrderRefundedEvent;
import com.wuling.common.mq.MqConstants;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PromotionRefundReconcileJobTest {
    @Test
    void crossCollationRefundKeysUseExactIdentityWithoutSuppressingDifferentOriginals() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:refund-collations-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table refund(id bigint primary key,refund_no varchar_ignorecase(64),order_no varchar(64),order_id bigint,amount bigint,status varchar(16),deleted int,complete_time datetime,create_time datetime)");
        jdbc.execute("create table orders(id bigint primary key,funding_settlement_paid bigint,promotion_settlement_refund_max_id bigint)");
        jdbc.execute("create table split_snapshot(order_id bigint,deleted int,promotion_rule_version bigint,create_time datetime)");
        jdbc.execute("create table promotion_refund_posting(refund_no varchar(64) primary key)");
        jdbc.execute("create table fund_order_refund_target(refund_no varchar(64) primary key)");
        jdbc.execute("create table fund_refund_retry(refund_no varchar(64) primary key,attempt_count int default 0,next_retry_at datetime default current_timestamp,last_error varchar(255))");
        jdbc.execute("create table fund_settlement_included_refund(order_id bigint,refund_no varchar(64))");
        jdbc.execute("create table settlement_record(order_id bigint,fund_channel varchar(16),deleted int)");
        jdbc.execute("create table funding_hardening_cutover(id int primary key,effective_time datetime,order_refund_effective_time datetime)");
        jdbc.execute("create table event_outbox(id bigint auto_increment primary key,aggregate_id varchar(64),event_type varchar(64),routing_key varchar(128),payload text)");
        jdbc.update("insert into funding_hardening_cutover values(1,'2025-01-01','2025-01-01')");
        for (int id = 1; id <= 6; id++) {
            jdbc.update("insert into orders values(?,100,null)", id);
            jdbc.update("insert into split_snapshot values(?,0,?,'2026-01-01')", id, id % 2 == 1 ? 1 : null);
            jdbc.update("insert into refund values(?,?,?, ?,100,'SUCCESS',0,'2026-01-02','2026-01-02')", id, "RF" + id, "M" + id, id);
            jdbc.update("insert into event_outbox(aggregate_id,event_type,routing_key,payload) values(?,?,?,?)", "M" + id,
                    "ORDER_REFUNDED", MqConstants.FINANCE_REVERSE_ROUTING_KEY,
                    "{\"orderId\":" + id + ",\"orderNo\":\"M" + id + "\",\"refundNo\":\"RF" + id + "\",\"refundAmount\":100}");
        }
        jdbc.update("insert into promotion_refund_posting values('rf1'),('RF3')");
        jdbc.update("insert into fund_order_refund_target values('rf2'),('RF6')");
        jdbc.update("insert into fund_refund_retry(refund_no,next_retry_at) values('rf1','2099-01-01'),('RF5','2099-01-01')");
        jdbc.update("insert into fund_settlement_included_refund values(2,'rf2'),(4,'RF4')");

        var ledger = mock(LedgerService.class);
        doAnswer(call -> { jdbc.update("insert into promotion_refund_posting values('RF1')"); return null; })
                .when(ledger).reverseForOrder("M1", "RF1", 10000);
        doAnswer(call -> { jdbc.update("insert into fund_order_refund_target values('RF2')"); return null; })
                .when(ledger).reverseForOrder("M2", "RF2", 10000);

        new PromotionRefundReconcileJob(jdbc, ledger, new ObjectMapper()).reconcile();

        verify(ledger).reverseForOrder("M1", "RF1", 10000);
        verify(ledger).reverseForOrder("M2", "RF2", 10000);
        verifyNoMoreInteractions(ledger);
    }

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
