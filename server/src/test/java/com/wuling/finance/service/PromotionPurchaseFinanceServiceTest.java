package com.wuling.finance.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PromotionPurchaseFinanceServiceTest {
    @Test void independentPurchaseIncomeAndRefundPostOnce() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:promotion-fees-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table promotion_purchase(order_no varchar(64) primary key,amount bigint,pay_status varchar(16),transaction_id varchar(64),pay_channel varchar(16),refund_no varchar(64))");
        jdbc.execute("create table promotion_purchase_finance(order_no varchar(64) primary key,amount bigint,income_posted int default 0,refund_posted int default 0,transaction_id varchar(128),refund_no varchar(64),review_reason varchar(255),next_retry_at timestamp default current_timestamp,payment_channel varchar(32),payer_merchant_no varchar(128))");
        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(32),deleted int)");
        jdbc.execute("create table subject_account(subject_id bigint primary key,available_balance bigint,deleted int default 0)");
        jdbc.execute("create table payment(order_no varchar(64),biz_type varchar(16),biz_no varchar(64),amount bigint,transaction_id varchar(64),channel varchar(16),standard_status varchar(16),deleted int default 0,fund_merchant_no varchar(64))");
        jdbc.execute("create table promotion_purchase_refund(order_no varchar(64),refund_no varchar(64),amount bigint,status varchar(16))");
        jdbc.update("insert into biz_subject values(1,'PLATFORM',0)");
        jdbc.update("insert into subject_account(subject_id,available_balance) values(1,19800)");
        jdbc.update("insert into promotion_purchase values('PR1',19800,'PAID','TX1','WECHAT',null)");
        LedgerService ledger=mock(LedgerService.class);
        PromotionPurchaseFinanceService finance=new PromotionPurchaseFinanceService(jdbc,ledger);
        TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        // 贸易服务远程回调先提交业务状态，但本地支付证明尚未提交时，不能记收入。
        tx.executeWithoutResult(s->finance.sync("PR1"));
        verify(ledger,never()).post(any());
        jdbc.update("insert into payment values('PR1','PROMOTION','PR1',19800,'TX1','YEEPAY','PAID',0,'real-provider')");
        tx.executeWithoutResult(s->finance.sync("PR1"));
        tx.executeWithoutResult(s->finance.sync("PR1"));
        assertEquals("YEEPAY",jdbc.queryForObject("select payment_channel from promotion_purchase_finance where order_no='PR1'",String.class));
        assertEquals("real-provider",jdbc.queryForObject("select payer_merchant_no from promotion_purchase_finance where order_no='PR1'",String.class));
        jdbc.update("update payment set fund_merchant_no='other-merchant' where order_no='PR1'");
        tx.executeWithoutResult(s->finance.sync("PR1"));
        assertNotNull(jdbc.queryForObject("select review_reason from promotion_purchase_finance where order_no='PR1'",String.class));
        verify(ledger,times(1)).post(any());
        jdbc.update("update payment set fund_merchant_no='real-provider' where order_no='PR1'");
        jdbc.update("update promotion_purchase set pay_status='REFUNDED',refund_no='PRR1' where order_no='PR1'");
        tx.executeWithoutResult(s->finance.sync("PR1"));
        verify(ledger,times(1)).post(any());
        jdbc.update("update payment set standard_status='REFUNDED' where order_no='PR1'");
        jdbc.update("insert into promotion_purchase_refund values('PR1','PRR1',19800,'SUCCESS')");
        // 余额不足仅实际扣回，剩余义务记录一次，后续同步不再全额尝试。
        jdbc.update("update subject_account set available_balance=1200 where subject_id=1");
        var recoveries=mock(FundRecoveryService.class);finance.setRecoveries(recoveries);
        tx.executeWithoutResult(s->finance.sync("PR1"));
        tx.executeWithoutResult(s->finance.sync("PR1"));
        ArgumentCaptor<LedgerService.Posting> post=ArgumentCaptor.forClass(LedgerService.Posting.class);
        verify(ledger,times(2)).post(post.capture());
        assertEquals(19800,post.getAllValues().get(0).changeAmount());
        assertEquals(-1200,post.getAllValues().get(1).changeAmount());
        verify(recoveries,times(1)).recordPromotionPurchaseRecovery("PROMOTION_PURCHASE:PR1","PR1",1L,19800L,1200L);
        assertEquals("PROMOTION_LEVEL_FEE",post.getValue().bizType());
        assertNull(post.getValue().orderId());
        jdbc.update("update promotion_purchase set pay_status='PAID' where order_no='PR1'");
        tx.executeWithoutResult(s->finance.sync("PR1"));
        assertNotNull(jdbc.queryForObject("select review_reason from promotion_purchase_finance where order_no='PR1'",String.class));
        verify(ledger,times(2)).post(any());
    }
}
