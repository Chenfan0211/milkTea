package com.wuling.finance.service;

import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.entity.SubjectAccount;
import com.wuling.finance.mapper.*;
import com.wuling.subject.port.SubjectQueryPort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedOrderRefundIntegrationTest {
    @Test
    void lateOrdinaryDirectRefundIsDurableAndExactlyOnceEvenWithZeroBalance() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:managed-refund-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table reconcile_issue(id bigint primary key)");
        try(var conn=ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V131__funding_recovery_subsidy_audit.sql"));
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V132__order_refund_recovery_integrity.sql"));
        }
        jdbc.execute("create table orders(id bigint primary key,promotion_settlement_refund_max_id bigint,order_no varchar(64),status varchar(16),refund_status varchar(16),paid_amount bigint,deleted int,promotion_settlement_paid bigint,funding_settlement_paid bigint)");
        jdbc.execute("create table fund_settlement_included_refund(refund_no varchar(64) primary key,order_id bigint,amount bigint)");
        // 历史退款表使用大小写不敏感的字符串规则；新凭证表使用不同的比较规则。
        jdbc.execute("create table refund(id bigint primary key,order_id bigint,refund_no varchar_ignorecase(64),amount bigint,complete_time datetime,status varchar(16),deleted int)");
        jdbc.execute("create table split_snapshot(order_id bigint primary key,promotion_rule_version bigint,create_time datetime,deleted int)");
        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(16),deleted int)");
        jdbc.execute("create table refund_dispatch_history(order_no varchar(64),review_status varchar(16))");
        jdbc.execute("create table balance_pay_intent(order_no varchar(64),status varchar(16),deleted int)");
        jdbc.update("insert into biz_subject values(99,'PLATFORM',0)");
        jdbc.update("insert into orders values(1,null,'ORDER1','COMPLETED','REFUNDED',1000000,0,null,null)");
        jdbc.update("insert into split_snapshot values(1,null,'2026-01-01',0)");
        jdbc.update("insert into refund values(1,1,'RF1',1,'2030-01-01','SUCCESS',0)");
        jdbc.update("insert into refund values(2,1,'RF2',2,'2030-01-02','SUCCESS',0)");
        var accounts=mock(SubjectAccountMapper.class);
        var account=new SubjectAccount();account.setId(10L);account.setSubjectId(5L);account.setRoleType("STORE");account.setAvailableBalance(0L);account.setDepositBalance(0L);
        when(accounts.selectOne(any())).thenReturn(account);
        when(accounts.selectBySubjectIdForUpdate(5L)).thenReturn(account);
        when(accounts.selectBySubjectIdForUpdate(99L)).thenReturn(new SubjectAccount());
        var records=mock(SettlementRecordMapper.class);
        var record=new SettlementRecord();record.setId(42L);record.setOrderId(1L);record.setSubjectId(5L);record.setAmount(1000000L);record.setOriginalAmount(1000000L);record.setStatus("SETTLED");record.setFundChannel("WXPAY");
        when(records.selectByOrderIdForUpdate(1L)).thenReturn(List.of(record));
        when(records.deductAmountIfCurrent(eq(42L),eq("SETTLED"),anyLong(),anyLong())).thenReturn(1);
        var snapshots=mock(SplitSnapshotMapper.class);when(snapshots.selectOrderIdByNo("ORDER1")).thenReturn(1L);
        var flows=mock(FundFlowMapper.class);
        var factory=new DefaultListableBeanFactory();
        var ledger=new LedgerService(mock(SplitRuleMapper.class),snapshots,accounts,flows,records,mock(ReconcileService.class),mock(SubjectQueryPort.class),new SplitCalculator(),new DataSourceTransactionManager(ds),mock(DepositRecordMapper.class),factory.getBeanProvider(com.wuling.finance.divide.DivideRefundService.class),jdbc);
        factory.registerSingleton("ledger",ledger);
        ledger.setFundRecovery(new FundRecoveryService(jdbc,accounts,factory.getBeanProvider(LedgerService.class)));

        // 模拟极小真实退款被比例字段舍入到全退值，必须以已成功退款分值为准。
        ledger.reverseForOrder("ORDER1","RF1",10000);
        ledger.reverseForOrder("ORDER1","RF1",10000);
        assertEquals(999999L,record.getAmount());
        ledger.reverseForOrder("ORDER1","RF2",10000);
        assertEquals(999997L,record.getAmount());
        assertEquals(3L,record.getRefundedAmount());
        assertEquals(2L,jdbc.queryForObject("select count(*) from fund_order_refund_target",Long.class));
        assertEquals(3L,jdbc.queryForObject("select sum(receivable_amount) from fund_recovery",Long.class));
        verify(flows,never()).insert(any(com.wuling.finance.entity.FundFlow.class));

        // 整单退款已完成，迟到的核销事件不再生成可提现收入。
        jdbc.update("insert into orders values(2,null,'ORDER2','REFUNDED','REFUNDED',100,0,null,null)");
        jdbc.update("insert into refund values(3,2,'RF3',100,'2030-01-03','SUCCESS',0)");
        assertNull(ledger.executeSplit(2L,"ORDER2",100L,1,5L,null,null,0L,List.of()));
        verify(snapshots,never()).insert(any(com.wuling.finance.entity.SplitSnapshot.class));

        // 同一原退款行曾经失败后换号，不能被历史最大 ID 错误视为收货前已退款。
        jdbc.update("update orders set funding_settlement_paid=1000000,promotion_settlement_refund_max_id=100 where id=1");
        jdbc.update("insert into fund_settlement_included_refund values('RF-OLD-RETRY',1,2)");
        // 仅大小写不同的历史凭证不等于当前真实退款号，不能压掉本次资金冲正。
        jdbc.update("insert into fund_settlement_included_refund values('rf-new-retry',1,2)");
        jdbc.update("insert into refund values(4,1,'RF-NEW-RETRY',2,'2030-01-04','SUCCESS',0)");
        ledger.reverseForOrder("ORDER1","RF-NEW-RETRY",10000);
        assertEquals(999995L,record.getAmount());
        assertEquals(5L,jdbc.queryForObject("select sum(receivable_amount) from fund_recovery",Long.class));

        // 同一秒内旧退款行重试成功，原事件出站顺序仍必须优先于退款记录 ID。
        jdbc.execute("create table promotion_refund_posting(refund_no varchar(64) primary key,order_id bigint,commission_refund bigint,region_refund bigint)");
        jdbc.execute("create table event_outbox(id bigint primary key,aggregate_type varchar(64),aggregate_id varchar(64),event_type varchar(64),routing_key varchar(128),payload varchar(2048))");
        jdbc.update("insert into orders values(3,null,'ORDER3','COMPLETED','REFUNDED',100,0,100,100)");
        jdbc.update("insert into split_snapshot values(3,1,'2026-01-01',0)");
        jdbc.update("insert into refund values(5,3,'RF-RETRIED',10,'2030-02-01 01:02:03','SUCCESS',0)");
        jdbc.update("insert into refund values(6,3,'RF-EARLY-SUCCESS',10,'2030-02-01 01:02:03','SUCCESS',0)");
        jdbc.update("insert into promotion_refund_posting values('rf-early-success',3,0,0)");
        String routingKey=com.wuling.common.mq.MqConstants.FINANCE_REVERSE_ROUTING_KEY;
        jdbc.update("insert into event_outbox values(1,'ORDER','ORDER3','ORDER_REFUNDED',?,?)",routingKey,
                "{\"orderId\":3,\"orderNo\":\"ORDER3\",\"refundNo\":\"RF-EARLY-SUCCESS\",\"refundAmount\":10}");
        jdbc.update("insert into event_outbox values(2,'ORDER','ORDER3','ORDER_REFUNDED',?,?)",routingKey,
                "{\"orderId\":3,\"orderNo\":\"ORDER3\",\"refundNo\":\"RF-RETRIED\",\"refundAmount\":10}");
        when(snapshots.selectOrderIdByNo("ORDER3")).thenReturn(3L);
        var promotionRecord=new SettlementRecord();promotionRecord.setId(43L);promotionRecord.setOrderId(3L);promotionRecord.setSubjectId(5L);
        promotionRecord.setAmount(100L);promotionRecord.setOriginalAmount(100L);promotionRecord.setStatus("SETTLED");promotionRecord.setFundChannel("WXPAY");
        when(records.selectByOrderIdForUpdate(3L)).thenReturn(List.of(promotionRecord));
        when(records.deductAmountIfCurrent(eq(43L),eq("SETTLED"),anyLong(),anyLong())).thenReturn(1);
        assertThrows(IllegalStateException.class,()->ledger.reverseMallAfterSale("ORDER3","RF-RETRIED",1000,
                java.util.Map.of(5L,10L),0L,0L,0L,0L,10L,0L));
        ledger.reverseMallAfterSale("ORDER3","RF-EARLY-SUCCESS",1000,java.util.Map.of(5L,10L),0L,0L,0L,0L,10L,0L);
        ledger.reverseMallAfterSale("ORDER3","RF-RETRIED",1000,java.util.Map.of(5L,10L),0L,0L,0L,0L,10L,0L);
        ledger.reverseMallAfterSale("ORDER3","RF-EARLY-SUCCESS",1000,java.util.Map.of(5L,10L),0L,0L,0L,0L,10L,0L);
        assertEquals(80L,promotionRecord.getAmount());
        assertEquals(20L,jdbc.queryForObject("select sum(commission_refund) from promotion_refund_posting where order_id=3",Long.class));
    }
}
