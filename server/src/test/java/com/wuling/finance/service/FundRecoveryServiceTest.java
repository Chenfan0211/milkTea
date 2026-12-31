package com.wuling.finance.service;

import com.wuling.finance.entity.SubjectAccount;
import com.wuling.finance.mapper.SubjectAccountMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class FundRecoveryServiceTest {
    @Test
    void dividendInsufficientBalanceCreatesReceivableAndDeductsOnlyOnce() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:fund-recover-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table reconcile_issue(id bigint primary key)");
        try (var conn = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/migration/V131__funding_recovery_subsidy_audit.sql"));
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/migration/V132__order_refund_recovery_integrity.sql"));
        }
        var accounts = mock(SubjectAccountMapper.class);
        var account = new SubjectAccount();
        account.setAvailableBalance(20L);
        when(accounts.selectBySubjectIdForUpdate(5L)).thenReturn(account);
        var ledger = mock(LedgerService.class);
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("ledger", ledger);
        var service = new FundRecoveryService(jdbc, accounts, factory.getBeanProvider(LedgerService.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        assertEquals(20L, tx.execute(status -> service.recoverDividend("D1", "DIVIDEND:2026-12-29", 5L, 75L)).longValue());
        assertEquals(20L, tx.execute(status -> service.recoverDividend("D1", "DIVIDEND:2026-12-29", 5L, 75L)).longValue());
        verify(ledger, times(1)).post(argThat(post -> post.changeAmount() == -20L));
        assertEquals(55L, jdbc.queryForObject("select receivable_amount from fund_recovery where recovery_no='D1'", Long.class));
        assertTrue(service.hasOpenRecovery(5L));

        tx.executeWithoutResult(status -> service.recordChannelReturn("PROMOTION_DIVIDEND", "DIVIDEND:2026-12-29", 5L, "R1", 40L));
        tx.executeWithoutResult(status -> service.recordChannelReturn("PROMOTION_DIVIDEND", "DIVIDEND:2026-12-29", 5L, "R1", 40L));
        assertEquals(40L, jdbc.queryForObject("select channel_returned_amount from fund_recovery where recovery_no='D1'", Long.class));
        assertEquals(55L, jdbc.queryForObject("select receivable_amount from fund_recovery where recovery_no='D1'", Long.class));
        verify(ledger, times(1)).post(any());

        // 渠道后来撤回原成功凭证时，实扣、应收和历史归还证据均不被篡改。
        jdbc.execute("create table promotion_dividend_fund_request(request_no varchar(64), direction varchar(8), status varchar(16),credit_fen bigint)");
        jdbc.execute("create table stored_value_fund_transfer(request_no varchar(64), operation varchar(8), status varchar(16),credited_amount bigint)");
        jdbc.update("insert into promotion_dividend_fund_request values('R1','RETURN','REVIEW',40)");
        var reconcile=new FundingReconcileService(jdbc,service);
        reconcile.refreshChannelReturnReview();
        assertEquals(40L,jdbc.queryForObject("select channel_review_amount from fund_recovery where recovery_no='D1'",Long.class));
        assertEquals(40L,jdbc.queryForObject("select channel_returned_amount from fund_recovery where recovery_no='D1'",Long.class));
        jdbc.update("update promotion_dividend_fund_request set status='SUCCESS'");
        reconcile.refreshChannelReturnReview();
        assertEquals(0L,jdbc.queryForObject("select channel_review_amount from fund_recovery where recovery_no='D1'",Long.class));
        jdbc.update("update promotion_dividend_fund_request set credit_fen=39");
        reconcile.refreshChannelReturnReview();
        assertEquals(40L,jdbc.queryForObject("select channel_review_amount from fund_recovery where recovery_no='D1'",Long.class));

        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(16),deleted int)");
        jdbc.update("insert into biz_subject values(99,'PLATFORM',0)");
        when(accounts.selectBySubjectIdForUpdate(99L)).thenReturn(new SubjectAccount());
        tx.executeWithoutResult(status->service.recoverOutstanding("D1",10L,"PROOF1",6L));
        assertEquals(30L,jdbc.queryForObject("select local_recovered_amount from fund_recovery where recovery_no='D1'",Long.class));
        assertEquals(20L,tx.execute(status->service.recoverDividend("D1","DIVIDEND:2026-12-29",5L,75L)).longValue());
        tx.execute(status->service.recoverDividend("D2","DIVIDEND:2026-12-29",5L,75L));
        assertThrows(com.wuling.common.exception.BusinessException.class,()->tx.executeWithoutResult(status->service.recoverOutstanding("D2",10L,"PROOF1",6L)));
    }
}
