package com.wuling.finance.service;

import com.wuling.common.exception.BusinessException;
import com.wuling.finance.yeepay.YeepayConfigReader;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FundingSubsidyServiceTest {
    @Test
    void refundChangesCurrentGapAndPendingSubsidyCanBeCancelledWithoutReleasingFunds() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:subsidy-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table reconcile_issue(id bigint primary key)");
        try(var conn=ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V131__funding_recovery_subsidy_audit.sql"));
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V132__order_refund_recovery_integrity.sql"));
        }
        jdbc.execute("create table settlement_record(id bigint primary key,order_id bigint,order_no varchar(64),subject_id bigint,fund_channel varchar(16),status varchar(16),deleted int)");
        jdbc.execute("create table payment(channel varchar(16),transaction_id varchar(128),deleted int)");
        jdbc.execute("create table withdrawal(payout_channel varchar(16),provider_settlement_no varchar(128),deleted int)");
        jdbc.execute("create table stored_value_fund_transfer(channel_no varchar(128),detail_no varchar(128))");
        jdbc.execute("create table promotion_dividend_fund_request(channel_no varchar(128),detail_no varchar(128))");
        jdbc.execute("create table stored_value_recharge_collect(channel_no varchar(128),detail_no varchar(128))");
        jdbc.update("insert into settlement_record values(1,1,'M1',5,'STORED_VALUE','SETTLED',0)");
        var config=mock(YeepayConfigReader.class);when(config.platformMerchantNo()).thenReturn("YP1");
        var funding=mock(StoredValueSettlementFundingService.class);when(funding.orderFunding(1L)).thenReturn(gap(100));
        var service=new FundingSubsidyService(jdbc,config,funding);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.execute(s->service.propose("S1","M1",5,"YEEPAY","YP1",100,11));
        when(funding.orderFunding(1L)).thenReturn(gap(30));
        assertThrows(BusinessException.class,()->tx.execute(s->service.confirm("S1",100,"P1",22)));
        assertEquals("PENDING",jdbc.queryForObject("select status from funding_subsidy where subsidy_no='S1'",String.class));
        tx.execute(s->service.cancel("S1","退款后金额已变更",11));
        assertEquals("CANCELED",jdbc.queryForObject("select status from funding_subsidy where subsidy_no='S1'",String.class));
        tx.execute(s->service.propose("S2","M1",5,"YEEPAY","YP1",30,11));
        assertThrows(BusinessException.class,()->tx.execute(s->service.confirm("S2",30,"P2",11)));
        jdbc.update("insert into payment values('YEEPAY','ORIGINAL_PAY',0)");
        assertThrows(BusinessException.class,()->tx.execute(s->service.confirm("S2",30,"ORIGINAL_PAY",22)));
        tx.execute(s->service.confirm("S2",30,"P2",22));
        assertEquals(30L,jdbc.queryForObject("select confirmed_amount from funding_subsidy where subsidy_no='S2'",Long.class));
        assertThrows(BusinessException.class,()->tx.execute(s->service.cancel("S2","不可撤销已确认到账",11)));
    }

    private StoredValueSettlementFundingService.OrderFunding gap(long amount) {
        var pool=new StoredValueSettlementFundingService.Pool("PLATFORM_GAP","GAP",null,null);
        var part=new StoredValueSettlementFundingService.Part(pool,amount);
        var target=new StoredValueSettlementFundingService.Amounts(0,0,amount);
        var record=new StoredValueSettlementFundingService.RecordFunding(1,1,5,amount,target,List.of(part),Map.of(),0,0,0,0,false,false);
        return new StoredValueSettlementFundingService.OrderFunding(target,List.of(part),List.of(record),true,false);
    }
}
