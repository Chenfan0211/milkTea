package com.wuling.finance.service;

import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.mapper.WithdrawalMapper;
import com.wuling.finance.port.PayoutPort;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WithdrawalDispatchTaskServiceTest {
    @Test
    void readyTasksSurviveWorkerRestartAndExpiredLeaseOnlyQueries() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table withdrawal_dispatch_task(withdrawal_id bigint primary key,request_no varchar(64) unique,channel varchar(16),merchant_no varchar(64),amount bigint,state varchar(16),attempt_count int default 0,next_retry_at timestamp default current_timestamp,lease_until timestamp,claim_token varchar(36),last_error varchar(255),last_submit_at timestamp,last_query_at timestamp,create_time timestamp default current_timestamp)");
        var mapper = mock(WithdrawalMapper.class);
        var manager = new DataSourceTransactionManager(ds);
        var taskService = new WithdrawalDispatchTaskService(jdbc,mapper,manager);
        var w = new Withdrawal();
        w.setId(1L); w.setWithdrawNo("WD1"); w.setAmount(10000L); w.setStatus("APPROVED"); w.setPayoutChannel("YEEPAY");
        when(mapper.selectByIdForUpdate(1L)).thenReturn(w);
        taskService.enqueue(w, PayoutPort.Payee.ofYeepay(1L,"SUB","CARD"));
        assertEquals(java.util.List.of(1L), taskService.due());
        var recovered = new WithdrawalDispatchTaskService(jdbc,mapper,manager);
        var first = recovered.claim(1L);
        assertNotNull(first); assertTrue(first.submit());
        assertTrue(taskService.ownsFirstClaim(first));
        assertEquals("PROCESSING",w.getStatus());
        assertNull(taskService.claim(1L));
        jdbc.update("update withdrawal_dispatch_task set lease_until=dateadd('MINUTE',-1,current_timestamp) where withdrawal_id=1");
        var second = taskService.claim(1L);
        assertNotNull(second); assertFalse(second.submit()); assertEquals("SUB",second.merchant());
        assertFalse(taskService.ownsFirstClaim(first));
        recovered.retry(first,"expired worker");
        assertEquals(second.token(),jdbc.queryForObject("select claim_token from withdrawal_dispatch_task where withdrawal_id=1",String.class));
        taskService.terminal(1L,"PAID");
        recovered.retry(second,"late result");
        assertEquals("SUCCESS",jdbc.queryForObject("select state from withdrawal_dispatch_task where withdrawal_id=1",String.class));
    }

    @Test
    void oldUnknownBackoffDoesNotStarveNewWithdrawal() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table withdrawal_dispatch_task(withdrawal_id bigint primary key,request_no varchar(64),channel varchar(16),merchant_no varchar(64),amount bigint,state varchar(16),attempt_count int default 0,next_retry_at timestamp default current_timestamp,lease_until timestamp,claim_token varchar(36),last_error varchar(255),last_submit_at timestamp,last_query_at timestamp,create_time timestamp default current_timestamp)");
        var mapper = mock(WithdrawalMapper.class);
        var tasks = new WithdrawalDispatchTaskService(jdbc,mapper,new DataSourceTransactionManager(ds));
        for (long id=1;id<=101;id++) {
            var w = new Withdrawal(); w.setId(id);w.setWithdrawNo("WD"+id);w.setAmount(100L);w.setStatus("APPROVED");w.setPayoutChannel("YEEPAY");
            when(mapper.selectByIdForUpdate(id)).thenReturn(w);
            tasks.enqueue(w,PayoutPort.Payee.ofYeepay(id,"SUB","CARD"));
        }
        jdbc.update("update withdrawal_dispatch_task set state='PROCESSING', create_time=dateadd('DAY',-2,current_timestamp) where withdrawal_id<=100");
        for (Long id: tasks.due()) tasks.retry(tasks.claim(id),"unknown");
        assertEquals(java.util.List.of(101L),tasks.due());
        assertEquals(100L,jdbc.queryForObject("select count(*) from withdrawal_dispatch_task where state='REVIEW'",Long.class));
    }

    @Test
    void finalProviderReceiptIsUniqueAndCanOnlyBeAuditedByOriginalRequest() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table withdrawal(id bigint primary key,withdraw_no varchar(64),amount bigint,status varchar(16),payout_channel varchar(16),provider_settlement_no varchar(128),deleted tinyint default 0)");
        jdbc.execute("create table withdrawal_dispatch_task(withdrawal_id bigint primary key,request_no varchar(64),channel varchar(16),merchant_no varchar(64),amount bigint,state varchar(16),attempt_count int default 0,next_retry_at timestamp default current_timestamp,lease_until timestamp,claim_token varchar(36),last_error varchar(255),last_submit_at timestamp,last_query_at timestamp,create_time timestamp default current_timestamp)");
        try(var connection=ds.getConnection()) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,new org.springframework.core.io.ClassPathResource("db/migration/V135__payout_evidence_integrity.sql"));
        }
        jdbc.update("insert into withdrawal(id,withdraw_no,amount,status,payout_channel,provider_settlement_no) values(1,'WD1',500,'PAID','YEEPAY','R1')");
        assertThrows(org.springframework.dao.DuplicateKeyException.class,()->jdbc.update("insert into withdrawal(id,withdraw_no,amount,status,payout_channel,provider_settlement_no) values(2,'WD2',500,'PAID','YEEPAY','R1')"));
        var mapper=mock(WithdrawalMapper.class);
        var w=new Withdrawal();w.setId(1L);w.setWithdrawNo("WD1");w.setPayoutChannel("YEEPAY");w.setAmount(500L);w.setStatus("PAID");w.setProviderSettlementNo("R1");
        when(mapper.selectByIdForUpdate(1L)).thenReturn(w);
        var tasks=new WithdrawalDispatchTaskService(jdbc,mapper,new DataSourceTransactionManager(ds));
        tasks.enqueue(w,PayoutPort.Payee.ofYeepay(1L,"ORIGINAL","CARD"));
        tasks.terminal(1L,"PAID");
        jdbc.update("update withdrawal_dispatch_task set next_retry_at=dateadd('MINUTE',-1,current_timestamp) where withdrawal_id=1");
        assertEquals(java.util.List.of(1L),tasks.auditDue());
        var audit=tasks.claimTerminalAudit(1L);
        assertNotNull(audit);assertFalse(audit.submit());assertEquals("ORIGINAL",audit.merchant());
        assertNull(tasks.claimTerminalAudit(1L));
        tasks.completeTerminalAudit(audit,false,true);
        assertEquals("终态复查渠道状态或金额凭证异常",jdbc.queryForObject("select last_error from withdrawal_dispatch_task where withdrawal_id=1",String.class));
        assertEquals(java.util.List.of(),tasks.auditDue());
        assertEquals("SUCCESS",jdbc.queryForObject("select state from withdrawal_dispatch_task where withdrawal_id=1",String.class));
    }
}
