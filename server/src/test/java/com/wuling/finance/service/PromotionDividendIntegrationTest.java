package com.wuling.finance.service;

import com.wuling.promotion.PromotionIdentityService;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PromotionDividendIntegrationTest {
    @Test void migratesAndSettlesDayIdempotentlyThenAdjustsOriginalCohort() throws Exception {
        var dataSource=new DriverManagerDataSource("jdbc:h2:mem:promotion-finance-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(dataSource);
        jdbc.execute("create table orders(id bigint primary key,user_id bigint,order_type varchar(16),paid_amount bigint,complete_time timestamp,deleted int default 0,order_no varchar(64),funding_settlement_paid bigint)");
        jdbc.execute("create table fund_settlement_included_refund(order_id bigint,refund_no varchar(64) primary key,amount bigint)");
        jdbc.execute("create table refund_dispatch_history(order_no varchar(64),review_status varchar(16))");
        jdbc.execute("create table balance_pay_intent(order_no varchar(64),status varchar(20),deleted int default 0)");
        jdbc.execute("create table split_snapshot(id bigint primary key,order_id bigint,deleted int default 0)");
        jdbc.execute("create table refund(id bigint primary key,order_id bigint,refund_no varchar(64),status varchar(16),deleted int default 0)");
        jdbc.execute("create table settlement_record(id bigint primary key,order_id bigint,subject_id bigint,amount bigint,status varchar(16),fund_channel varchar(16),deleted int default 0)");
        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(32),deleted int default 0)");
        jdbc.execute("create table subject_account(subject_id bigint primary key,available_balance bigint,deleted int default 0)");
        jdbc.update("insert into orders(id,user_id,order_type,paid_amount,complete_time) values(9,77,'MALL',10000,'2026-12-28 10:00:00')");
        String migration=new String(new ClassPathResource("db/migration/V125__mall_promotion_finance.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        // H2 MySQL mode requires one ADD COLUMN per ALTER and a standalone index statement.
        migration=migration.replaceFirst("(?s)ALTER TABLE orders(.*?)\\;", splitAlter(migration,"orders"))
                .replaceFirst("(?s)ALTER TABLE split_snapshot(.*?)\\;", splitAlter(migration,"split_snapshot"));
        try(var connection=dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,new ByteArrayResource(migration.getBytes(StandardCharsets.UTF_8)));
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V126__promotion_dividend_funding.sql"));
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V128__dividend_funding_integrity.sql"));
        }
        assertEquals(9L,jdbc.queryForObject("select order_id from mall_promotion_first_order where user_id=77",Long.class));
        jdbc.update("insert into biz_subject values(99,'PLATFORM',0)");
        jdbc.update("insert into subject_account(subject_id,available_balance) values(99,0)");
        LocalDate day=LocalDate.of(2026,12,29);
        for(int id=1;id<=2;id++) {
            int paid=id==1?30000:10000, platform=paid/2;
            jdbc.update("insert into orders(id,user_id,order_type,paid_amount,complete_time,promotion_rule_version,promotion_settlement_refund_max_id) values(?,?,'MALL',?,?,1,0)",id,100+id,paid,day.atTime(9,0));
            jdbc.update("insert into split_snapshot(id,order_id,promotion_owner_user_id,promotion_paid_amount,promotion_completed_date) values(?,?,?,?,?)",id,id,id,paid,day);
            jdbc.update("insert into settlement_record(id,order_id,subject_id,amount,status,fund_channel,deleted) values(?,?,99,?,'SETTLED','WXPAY',0)",id*10,id,platform);
            jdbc.update("insert into settlement_record(id,order_id,subject_id,amount,status,fund_channel,deleted) values(?,?,88,?,'SETTLED','WXPAY',0)",id*10+1,id,paid-platform);
        }
        PromotionIdentityService identities=mock(PromotionIdentityService.class);
        when(identities.dividendRulesAt(day)).thenReturn(Map.of("ruleVersion",1L,"platformMinBps",500));
        when(identities.dividendTierAt(1,day)).thenReturn(Map.of("subjectId",11L,"dividendTier","PRINCIPAL","dividendRateBps",500));
        when(identities.dividendTierAt(2,day)).thenReturn(Map.of("subjectId",12L,"dividendTier","PRINCIPAL","dividendRateBps",500));
        LedgerService ledger=mock(LedgerService.class);
        PromotionDividendService service=new PromotionDividendService(jdbc,ledger,identities);
        TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        var start=new java.util.concurrent.CountDownLatch(1);
        var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Void> settle=()->{
                start.await();
                tx.executeWithoutResult(s->service.settleDay(day));
                return null;
            };
            var first=executor.submit(settle);
            var second=executor.submit(settle);
            start.countDown();
            first.get(10,java.util.concurrent.TimeUnit.SECONDS);
            second.get(10,java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1L,jdbc.queryForObject("select count(*) from promotion_dividend_batch",Long.class));
        assertEquals(2L,jdbc.queryForObject("select count(*) from promotion_dividend_detail",Long.class));
        assertEquals(900L,jdbc.queryForObject("select total_amount from promotion_dividend_batch",Long.class));
        assertEquals(675L,jdbc.queryForObject("select amount from promotion_dividend_detail where user_id=1",Long.class));
        assertEquals(225L,jdbc.queryForObject("select wx_amount from promotion_dividend_detail where user_id=2",Long.class));
        tx.executeWithoutResult(s->service.settleDay(day));
        verify(ledger,times(3)).post(any());

        // 软删除或日期不符的旧快照不能冒充已完成分账，日批需暂停，恢复有效快照后才能复位。
        jdbc.update("update split_snapshot set deleted=1 where id=1");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals("ADJUSTMENT_PENDING",jdbc.queryForObject("select status from promotion_dividend_batch",String.class));
        jdbc.update("update split_snapshot set deleted=0 where id=1");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals("SETTLED",jdbc.queryForObject("select status from promotion_dividend_batch",String.class));
        verify(ledger,times(3)).post(any());

        // Refund half the first owner's transaction after payout; original eligible cohort remains frozen.
        jdbc.update("update settlement_record set amount=7500 where order_id=1");
        jdbc.update("insert into refund values(1,1,'R1','SUCCESS',0)");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals("ADJUSTMENT_PENDING",jdbc.queryForObject("select status from promotion_dividend_batch",String.class));
        jdbc.update("insert into promotion_refund_posting(refund_no,order_id) values('R1',1)");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals("SETTLED",jdbc.queryForObject("select status from promotion_dividend_batch",String.class));
        assertEquals(562L,jdbc.queryForObject("select total_amount from promotion_dividend_batch",Long.class));
        assertEquals(337L,jdbc.queryForObject("select a.amount from promotion_dividend_adjustment a join promotion_dividend_detail d on d.id=a.detail_id where d.user_id=1",Long.class));
        assertEquals(675L,jdbc.queryForObject("select amount from promotion_dividend_detail where user_id=1",Long.class));
        verify(identities,times(1)).dividendTierAt(1,day);

        // 储值来源查清后只调整来源渠道，保持原日资格及本地收益净额不变。
        jdbc.update("update settlement_record set fund_channel='STORED_VALUE' where order_id=2");
        StoredValueSettlementFundingService storedValue=mock(StoredValueSettlementFundingService.class);
        when(storedValue.confirmedOrderNet(2)).thenReturn(List.of(
                new StoredValueSettlementFundingService.ChannelNet("WXPAY",4000,2000),
                new StoredValueSettlementFundingService.ChannelNet("YEEPAY",6000,3000),
                new StoredValueSettlementFundingService.ChannelNet("UNKNOWN",0,0)));
        service.setStoredValueFunding(storedValue);
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals(562L,jdbc.queryForObject("select total_amount from promotion_dividend_batch",Long.class));
        assertEquals(135L,jdbc.queryForObject("select sum(a.yeepay_amount) from promotion_dividend_adjustment a "
                + "where a.id=(select max(b.id) from promotion_dividend_adjustment b where b.detail_id=a.detail_id)",Long.class));
        verify(ledger,times(5)).post(any());

        // 个人已全部提现，退款仍须持久化新权益和追偿义务，平台不能凭空回收未收到的钱。
        FundRecoveryService recoveries=mock(FundRecoveryService.class);
        service.setRecoveries(recoveries);
        jdbc.update("update settlement_record set status='CANCELED',amount=0 where order_id=1");
        jdbc.update("insert into refund values(2,1,'R2','SUCCESS',0)");
        jdbc.update("insert into promotion_refund_posting(refund_no,order_id) values('R2',1)");
        tx.executeWithoutResult(s->service.settleDay(day));
        verify(recoveries).recoverDividend(anyString(),eq("DIVIDEND:"+day),eq(11L),eq(337L));
        assertEquals(225L,jdbc.queryForObject("select total_amount from promotion_dividend_batch",Long.class));
        assertEquals(0L,jdbc.queryForObject("select a.amount from promotion_dividend_adjustment a join promotion_dividend_detail d "
                + "on d.id=a.detail_id where d.user_id=1 order by a.id desc limit 1",Long.class));
        assertEquals("SETTLED",jdbc.queryForObject("select status from promotion_dividend_batch",String.class));
        verify(ledger,times(5)).post(any());
        tx.executeWithoutResult(s->service.settleDay(day));
        verify(recoveries,times(1)).recoverDividend(anyString(),anyString(),anyLong(),anyLong());

        // 平台本地可用资金不足时，增加后的分红权益持续保留待入账，资金到位后自动释放一次。
        jdbc.update("update settlement_record set amount=6000 where id=20");
        jdbc.update("update settlement_record set amount=4000 where id=21");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals(275L,jdbc.queryForObject("select total_amount from promotion_dividend_batch",Long.class));
        assertEquals(50L,jdbc.queryForObject("select pending_credit_fen from promotion_dividend_detail where user_id=2",Long.class));
        verify(ledger,times(5)).post(any());
        jdbc.update("update subject_account set available_balance=50 where subject_id=99");
        tx.executeWithoutResult(s->service.settleDay(day));
        assertEquals(0L,jdbc.queryForObject("select pending_credit_fen from promotion_dividend_detail where user_id=2",Long.class));
        tx.executeWithoutResult(s->service.settleDay(day));
        verify(ledger,times(7)).post(any());
    }

    private String splitAlter(String migration,String table) {
        var expression=java.util.regex.Pattern.compile("(?s)ALTER TABLE "+table+"(.*?)\\;").matcher(migration);
        if (!expression.find()) throw new IllegalArgumentException(table);
        StringBuilder commands=new StringBuilder();
        for(String clause:expression.group(1).split(",")){
            String part=clause.trim();
            if (part.startsWith("ADD KEY")) commands.append("CREATE INDEX ").append(part.substring(8).trim().replaceFirst(" \\("," ON "+table+"(" )).append(";");
            else commands.append("ALTER TABLE ").append(table).append(" ").append(part).append(";");
        }
        return java.util.regex.Matcher.quoteReplacement(commands.toString());
    }
}
