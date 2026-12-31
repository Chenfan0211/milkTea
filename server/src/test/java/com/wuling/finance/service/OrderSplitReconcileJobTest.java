package com.wuling.finance.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.mq.MqConstants;
import com.wuling.finance.entity.SplitSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderSplitReconcileJobTest {
    @Test
    void originalCommittedEventRecoversMissingSplitButConflictingPayloadIsNeverBooked() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:split-replay-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table orders(id bigint primary key,order_no varchar(64),order_type varchar(16),paid_amount bigint,promotion_settlement_paid bigint,deleted int,status varchar(16),refund_status varchar(16),create_time datetime)");
        jdbc.execute("create table split_snapshot(order_id bigint,deleted int)");
        jdbc.execute("create table settlement_record(order_id bigint)");
        jdbc.execute("create table fund_flow(order_id bigint,biz_type varchar(64))");
        jdbc.execute("create table event_outbox(id bigint auto_increment primary key,aggregate_id varchar(64),event_type varchar(64),routing_key varchar(128),payload text)");
        try(var conn=ds.getConnection()) {ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V141__fund_split_replay.sql"));}
        jdbc.update("insert into orders(id,order_no,order_type,paid_amount,promotion_settlement_paid,deleted,status,refund_status,create_time) values(1,'M1','MALL',100,null,0,'COMPLETED',null,current_timestamp),(2,'M2','MALL',200,null,0,'COMPLETED',null,current_timestamp)");
        String first="{\"orderId\":1,\"orderNo\":\"M1\",\"paidAmount\":100,\"itemCount\":1,\"mallOrder\":true,\"lines\":[{\"supplierSubjectId\":2,\"amount\":100,\"costPrice\":30,\"platformCommission\":5,\"quantity\":1}]}";
        String second="{\"orderId\":2,\"orderNo\":\"M2\",\"paidAmount\":200,\"itemCount\":1,\"mallOrder\":true,\"lines\":[{\"supplierSubjectId\":2,\"amount\":200,\"costPrice\":30,\"platformCommission\":5,\"quantity\":1}]}";
        for (String payload:List.of(first,first,second,second.replace("200","201"))) {
            jdbc.update("insert into event_outbox(aggregate_id,event_type,routing_key,payload) values(?,?,?,?)",
                    payload.contains("M1")?"M1":"M2","MALL_ORDER_COMPLETED_SPLIT",MqConstants.FINANCE_SPLIT_ROUTING_KEY,payload);
        }
        var ledger=mock(LedgerService.class);
        var lines=List.of(new SplitCalculator.LineItem(2L,100L,5L,30L,1,0L));
        when(ledger.executeSplit(1L,"M1",100L,1,null,null,null,null,null,0L,lines,true,null)).thenAnswer(call->{
            jdbc.update("insert into split_snapshot(order_id,deleted) values(1,0)");return new SplitSnapshot();});
        var job=new OrderSplitReconcileJob(jdbc,ledger,new ObjectMapper());
        job.reconcile();job.reconcile();
        verify(ledger,times(1)).executeSplit(1L,"M1",100L,1,null,null,null,null,null,0L,lines,true,null);
        verifyNoMoreInteractions(ledger);
        assertEquals(1L,jdbc.queryForObject("select count(*) from split_snapshot where order_id=1",Long.class));
        assertEquals(1L,jdbc.queryForObject("select count(*) from fund_split_retry where order_id=2 and attempt_count=1 and last_error is not null",Long.class));
    }
}
