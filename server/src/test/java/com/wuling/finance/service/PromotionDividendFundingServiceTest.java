package com.wuling.finance.service;

import com.wuling.finance.port.YeepayBalancePort;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PromotionDividendFundingServiceTest {
    private JdbcTemplate jdbc;
    private YeepayBalancePort channel;
    private PromotionDividendFundingService service;
    private YeepayConfigReader config;
    private MerchantOnboardService onboard;

    @BeforeEach void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:dividend-funding-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table promotion_dividend_batch(id bigint primary key,stat_date date,status varchar(30))");
        jdbc.execute("create table promotion_dividend_detail(id bigint primary key,batch_id bigint,subject_id bigint,yeepay_amount bigint)");
        jdbc.execute("create table promotion_dividend_adjustment(id bigint auto_increment primary key,detail_id bigint,yeepay_amount bigint)");
        jdbc.execute("create table split_snapshot(id bigint primary key,order_id bigint,promotion_completed_date date,deleted int)");
        jdbc.execute("create table orders(id bigint primary key,promotion_settlement_refund_max_id bigint,order_no varchar(64),funding_settlement_paid bigint)");
        jdbc.execute("create table fund_settlement_included_refund(order_id bigint,refund_no varchar(64) primary key,amount bigint)");
        jdbc.execute("create table refund_dispatch_history(order_no varchar(64),review_status varchar(16))");
        jdbc.execute("create table balance_pay_intent(order_no varchar(64),status varchar(20),deleted int default 0)");
        jdbc.execute("create table refund(id bigint primary key,order_id bigint,status varchar(30),refund_no varchar(64),deleted int)");
        jdbc.execute("create table promotion_refund_posting(refund_no varchar(64) primary key)");
        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(30),deleted int)");
        jdbc.execute("create table subject_account(subject_id bigint primary key,deleted int default 0)");
        jdbc.execute("create table stored_value_fund_transfer(order_id bigint,operation varchar(20),merchant_no varchar(64),status varchar(20),channel_no varchar(64),fee_amount bigint,fee_budget_fen bigint)");
        jdbc.execute("create table settlement_record(id bigint primary key,order_id bigint,subject_id bigint,amount bigint,status varchar(30),fund_channel varchar(30),divide_status varchar(30),divide_merchant_no varchar(64),divide_receiver_no varchar(64),divided_amount bigint,deleted int,divide_request_id varchar(64),yeepay_divide_detail_no varchar(64))");
        try (var c = ds.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("db/migration/V126__promotion_dividend_funding.sql"));
            ScriptUtils.executeSqlScript(c, new ClassPathResource("db/migration/V128__dividend_funding_integrity.sql"));
            ScriptUtils.executeSqlScript(c, new ClassPathResource("db/migration/V134__dividend_fee_reservation.sql"));
        }
        jdbc.update("insert into promotion_dividend_batch(id,stat_date,status) values(1,'2026-12-29','SETTLED')");
        jdbc.update("insert into promotion_dividend_detail(id,batch_id,subject_id,yeepay_amount) values(1,1,10,900)");
        jdbc.update("insert into biz_subject values(99,'PLATFORM',0)");
        jdbc.update("insert into subject_account(subject_id) values(99)");
        jdbc.update("insert into split_snapshot values(1,1,'2026-12-29',0)");
        jdbc.update("insert into orders values(1,0,'M1',null)");
        jdbc.update("insert into settlement_record values(1,1,99,10000,'SETTLED','YEEPAY','SUCCESS','platform','platform',10000,0,'ORDER1','ORDER_DETAIL1')");
        channel = mock(YeepayBalancePort.class);
        when(channel.available()).thenReturn(true);
        when(channel.returnAvailable()).thenReturn(true);
        config = mock(YeepayConfigReader.class);
        when(config.platformMerchantNo()).thenReturn("platform");
        when(config.merchantNo()).thenReturn("parent");
        onboard = mock(MerchantOnboardService.class);
        when(onboard.isOnboarded(10L)).thenReturn(true);
        when(onboard.yeepayMerchantNo(10L)).thenReturn("receiver");
        service = new PromotionDividendFundingService(jdbc, new DataSourceTransactionManager(ds), config, onboard, channel);
        service.setBalanceDivideMaxFeeFen(0L);
    }

    @Test void uncertainRequestNeverResubmittedAndOnlyConfirmedMoneyReleased() {
        when(channel.apply(any())).thenThrow(new IllegalStateException("timeout"));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("PROCESSING", null, null, null));
        service.syncDetail(1L);
        assertEquals(0L, service.confirmedForDetail(1L));
        service.syncDetail(1L);
        verify(channel, times(1)).apply(any());
        verify(channel, times(1)).query(any());
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS", "YP1", "YPD1", null,900L,900L,0L));
        service.syncDetail(1L);
        service.syncDetail(1L);
        assertEquals(900L, service.confirmedForSubject(10L));
        assertEquals(1, service.requestsForBatch(1L).size());
        verify(channel, times(1)).apply(any());
    }

    @Test void pendingPayWhoseTargetShrinksBlocksOtherChannelUntilOriginalRequestResolved() {
        when(channel.apply(any())).thenReturn(YeepayBalancePort.Result.processing("timeout"))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS", "BACK1", "BACKD1", null,600L,600L,0L));
        service.syncDetail(1L);
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        assertEquals(600L, service.pendingReturnForSubject(10L));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS", "YP1", "YPD1", null,900L,900L,0L));
        service.syncDetail(1L);
        assertEquals(600L, service.pendingReturnForSubject(10L));
        service.syncDetail(1L);
        assertEquals(0L, service.pendingReturnForSubject(10L));
        assertEquals(300L, service.confirmedForSubject(10L));
    }

    @Test void retriedRefundIdCannotHideNewRefundNumberBehindOldSettlementCutoff() {
        jdbc.update("update orders set funding_settlement_paid=10000,promotion_settlement_refund_max_id=10 where id=1");
        jdbc.update("insert into fund_settlement_included_refund values(1,'OLD',100L)");
        jdbc.update("insert into refund values(1,1,'SUCCESS','NEW',0)");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        // 只有结算确认收货时已固化的真实退款编号才包含在当日权益中。
        jdbc.update("update refund set refund_no='OLD' where id=1");
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L));
        service.syncDetail(1L);
        verify(channel).apply(any());
    }

    @Test void conflictingBalancePayIntentHoldsExistingDividendAndPreventsNewPay() {
        jdbc.update("insert into balance_pay_intent(order_no,status) values('M1','REVIEW')");
        service.syncDetail(1L);verify(channel,never()).apply(any());
        jdbc.update("update balance_pay_intent set status='SUCCESS'");
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","D1",null,900L,900L,0L));
        service.syncDetail(1L);assertEquals(900L,service.confirmedForSubject(10L));
        jdbc.update("update balance_pay_intent set status='REVIEW'");
        assertEquals(0L,service.confirmedForSubject(10L));
    }

    @Test void adjustmentImmediatelyCapsWithdrawalAndReturnsToOriginalTransfer() {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS", "YP1", "YPD1", null,900L,900L,0L))
                .thenReturn(new YeepayBalancePort.Result("PROCESSING", null, null, null));
        service.syncDetail(1L);
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        assertEquals(300L, service.confirmedForDetail(1L));
        assertEquals(600L, service.pendingReturnForDetail(1L));
        service.syncDetail(1L);
        var captor=org.mockito.ArgumentCaptor.forClass(YeepayBalancePort.Request.class);
        verify(channel,times(2)).apply(captor.capture());
        var pay=captor.getAllValues().get(0);
        var back=captor.getAllValues().get(1);
        assertEquals(600L,back.amountFen());
        assertEquals(pay.requestNo(),back.originalRequestNo());
        assertEquals("YP1",back.originalChannelNo());
        assertEquals("YPD1",back.originalDetailNo());
        assertEquals(300L, service.confirmedForDetail(1L));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS", "BACK1", "BACKD1", null,600L,600L,0L));
        service.syncDetail(1L);
        assertEquals(0L, service.pendingReturnForDetail(1L));
        assertEquals(300L, service.confirmedForDetail(1L));
        assertEquals(2,service.requestsForBatch(1L).size());
    }

    @Test void unavailableProductOrUnconfirmedPlatformDoesNotDispatch() {
        when(channel.available()).thenReturn(false);
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        when(channel.available()).thenReturn(true);
        jdbc.update("update settlement_record set divide_status='PROCESSING'");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        jdbc.update("update settlement_record set divide_status='SUCCESS'");
        jdbc.update("update settlement_record set yeepay_divide_detail_no=null");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        jdbc.update("update settlement_record set yeepay_divide_detail_no='ORDER_DETAIL1'");
        jdbc.update("update settlement_record set divided_amount=899");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        jdbc.update("update settlement_record set divided_amount=10000");
        jdbc.update("update promotion_dividend_batch set status='ADJUSTMENT_PENDING'");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        assertEquals(0L,service.confirmedForSubject(10L));
    }

    @Test void feeCeilingIsRequiredAndReservedBeforeNewPayButNeverBlocksOriginalReturn() {
        service.setBalanceDivideMaxFeeFen(-1L);
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        jdbc.update("update settlement_record set divided_amount=905");
        service.setBalanceDivideMaxFeeFen(6L);
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        service.setBalanceDivideMaxFeeFen(5L);
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,905L,900L,5L))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,600L,600L,0L));
        service.syncDetail(1L);
        assertEquals(5L,jdbc.queryForObject("select fee_budget_fen from promotion_dividend_fund_request where direction='PAY'",Long.class));
        service.setBalanceDivideMaxFeeFen(-1L);
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        service.syncDetail(1L);
        verify(channel).apply(argThat(r -> r.isReturn() && r.amountFen()==600L));
        assertEquals(300L,service.confirmedForSubject(10L));
    }

    @Test void platformUnrecoveredDebtBlocksNewPayButOriginalRequestCanStillBeQueried() {
        var recoveries=mock(FundRecoveryService.class);
        service.setRecoveries(recoveries);
        when(recoveries.hasOpenRecovery(99L)).thenReturn(true);
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        when(recoveries.hasOpenRecovery(99L)).thenReturn(false);
        when(channel.apply(any())).thenReturn(YeepayBalancePort.Result.processing("timeout"));
        service.syncDetail(1L);
        when(recoveries.hasOpenRecovery(99L)).thenReturn(true);
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L));
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
        verify(channel).query(any());
        assertEquals(900L,service.confirmedForSubject(10L));
    }

    @Test void originalPayReplayDoesNotIncreaseItsPersistedFeeBudget() {
        service.setBalanceDivideMaxFeeFen(0L);
        when(channel.apply(any())).thenReturn(YeepayBalancePort.Result.processing("timeout"));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("NOT_FOUND",null,null,null));
        service.syncDetail(1L);
        jdbc.update("update promotion_dividend_fund_request set last_submit_time='2020-01-01 00:00:00'");
        service.setBalanceDivideMaxFeeFen(5L);
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
        verify(channel).query(any());
        assertEquals(0L,jdbc.queryForObject("select fee_budget_fen from promotion_dividend_fund_request",Long.class));
    }

    @Test void confirmedFailureFeeStillConsumesPlatformBudgetAndPostsOnlyOnce() {
        LedgerService ledger=mock(LedgerService.class);
        service.setLedger(ledger);
        service.setBalanceDivideMaxFeeFen(5L);
        jdbc.update("update settlement_record set divided_amount=905");
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("FAIL","FAILED1","FAILED1","已失败",5L,0L,5L));
        service.syncDetail(1L);
        assertEquals("FAIL",service.requestsForBatch(1L).get(0).get("status"));
        assertEquals(5L,service.requestsForBatch(1L).get(0).get("feeFen"));
        service.postPendingFees();
        service.postPendingFees();
        verify(ledger,times(1)).post(argThat(p->p.changeAmount()==-5L));
        jdbc.update("update promotion_dividend_fund_request set update_time='2020-01-01 00:00:00'");
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
    }

    @Test void storedValueFeeReservationsReduceTheSharedDailyBudget() {
        var stored=mock(StoredValueSettlementFundingService.class);
        service.setStoredValueFunding(stored);
        jdbc.update("update settlement_record set divided_amount=1000");
        jdbc.update("insert into split_snapshot values(2,2,'2026-12-29',0)");
        jdbc.update("insert into stored_value_fund_transfer(order_id,operation,merchant_no,status,fee_budget_fen) values(2,'PAY','platform','PROCESSING',91)");
        service.setBalanceDivideMaxFeeFen(10L);
        assertFalse(service.canReserveStoredValueFee(java.time.LocalDate.of(2026,12,29),"platform",910L));
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
        jdbc.update("update stored_value_fund_transfer set fee_budget_fen=90");
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,910L,900L,10L));
        service.syncDetail(1L);
        verify(channel).apply(any());
        assertFalse(service.canReserveStoredValueFee(java.time.LocalDate.of(2026,12,29),"platform",1L));
    }

    @Test void negativePlatformSettlementConsumesSameMerchantDailyBudgetBeforeDividend() {
        jdbc.update("update settlement_record set divided_amount=1000");
        jdbc.update("insert into split_snapshot values(2,2,'2026-12-29',0)");
        jdbc.update("insert into settlement_record values(2,2,99,-101,'SETTLED','YEEPAY','NONE','platform',null,0,0,null,null)");
        jdbc.update("insert into settlement_record values(3,2,88,201,'SETTLED','YEEPAY','SUCCESS','platform','supplier',201,0,'ORDER2','ORDER_DETAIL2')");
        service.syncDetail(1L);
        verify(channel,never()).apply(any());
    }

    @Test void aLegacySuccessWithoutActualCreditAndDetailEvidenceDoesNotReleaseMoney() {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L));
        service.syncDetail(1L);
        jdbc.update("update promotion_dividend_fund_request set credit_fen=null,detail_no=null,last_check_time='2020-01-01 00:00:00'");
        assertEquals(0L,service.confirmedForSubject(10L));
        assertEquals(900L,service.pendingReturnForSubject(10L));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L));
        service.recheckConfirmed();
        assertEquals(900L,service.confirmedForSubject(10L));
        assertEquals(0L,service.pendingReturnForSubject(10L));
    }

    @Test void definitiveMissingQueryAfterGraceRetriesOnlyOriginalRequest() {
        when(channel.apply(any())).thenReturn(YeepayBalancePort.Result.processing("timeout"))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS", "YP1", "YPD1", null,900L,900L,0L));
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("NOT_FOUND", null, null, null));
        service.syncDetail(1L);
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
        jdbc.update("update promotion_dividend_fund_request set last_submit_time='2020-01-01 00:00:00'");
        service.syncDetail(1L);
        var captor=org.mockito.ArgumentCaptor.forClass(YeepayBalancePort.Request.class);
        verify(channel,times(2)).apply(captor.capture());
        assertEquals(captor.getAllValues().get(0), captor.getAllValues().get(1));
        assertEquals(1,service.requestsForBatch(1L).size());
        assertEquals(900L,service.confirmedForDetail(1L));
    }

    @Test void aLateConfirmedFailureRevokesEligibility() {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS", "YP1", "YPD1", null,900L,900L,0L));
        service.syncDetail(1L);
        assertEquals(900L, service.confirmedForSubject(10L));
        jdbc.update("update promotion_dividend_fund_request set last_check_time='2020-01-01 00:00:00'");
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("FAIL", null, null, "渠道冲退"));
        service.recheckConfirmed();
        assertEquals(0L, service.confirmedForSubject(10L));
        // 历史确认成功后查询失败，不代表本金已实际归还平台，不可另起请求重新发放。
        assertEquals("REVIEW", service.requestsForBatch(1L).get(0).get("status"));
        assertEquals(900L, service.pendingReturnForSubject(10L));
        jdbc.update("update promotion_dividend_fund_request set update_time='2020-01-01 00:00:00'");
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
        assertEquals(1,service.requestsForBatch(1L).size());
    }

    @Test void confirmedPlatformFeeIsPostedOnceAndRecipientReturnFeeReducesCash() {
        LedgerService ledger = mock(LedgerService.class);
        service.setLedger(ledger);
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,903L,900L,3L))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,610L,600L,10L));
        service.syncDetail(1L);
        service.postPendingFees();
        service.postPendingFees();
        verify(ledger,times(1)).post(argThat(p -> p.changeAmount()==-3L && p.subjectId()==99L && "YEEPAY_FUND_FEE".equals(p.bizType())));
        assertTrue((Boolean)service.requestsForBatch(1L).get(0).get("feePosted"));
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        when(channel.available()).thenReturn(false);
        service.syncDetail(1L);
        assertEquals(290L,service.confirmedForDetail(1L));
        assertEquals(0L,service.pendingReturnForDetail(1L));
        service.postPendingFees();
        verify(ledger,times(1)).post(any());
    }

    @Test void derivedFeeIsRetainedInBudgetEvenAfterLateFailure() {
        LedgerService ledger=mock(LedgerService.class);
        service.setLedger(ledger);
        jdbc.update("update settlement_record set divided_amount=905");
        // 实收900分，实际平台扣款906分，渠道未单独返回手续费。
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,906L,900L,null));
        service.syncDetail(1L);
        service.postPendingFees();
        assertEquals(6L,service.requestsForBatch(1L).get(0).get("feeFen"));
        verify(ledger).post(argThat(p -> p.changeAmount()==-6L));
        jdbc.update("update promotion_dividend_fund_request set last_check_time='2020-01-01 00:00:00'");
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("FAIL",null,null,"渠道冲退"));
        service.recheckConfirmed();
        jdbc.update("update promotion_dividend_fund_request set update_time='2020-01-01 00:00:00'");
        // 旧本金冲退，实付手续费仍占平台预算：905-6<900，不可重新发放。
        service.syncDetail(1L);
        verify(channel,times(1)).apply(any());
    }

    @Test void historicalReturnIsRecheckedAndMismatchHoldsCrossChannelCredit() {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,600L,600L,0L));
        service.syncDetail(1L);
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        assertEquals(600L,service.pendingReturnForSubject(10L));
        service.syncDetail(1L);
        assertEquals(0L,service.pendingReturnForSubject(10L));
        jdbc.update("update promotion_dividend_fund_request set last_check_time='2020-01-01 00:00:00' where direction='RETURN'");
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("FAIL",null,null,"退回凭证反转"));
        service.recheckConfirmed();
        verify(channel).query(argThat(YeepayBalancePort.Request::isReturn));
        assertEquals(0L,service.confirmedForSubject(10L));
        assertTrue(service.pendingReturnForSubject(10L)>0);
        jdbc.update("update promotion_dividend_fund_request set last_check_time='2020-01-01 00:00:00' where direction='RETURN'");
        when(channel.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,600L,600L,0L));
        service.recheckConfirmed();
        assertEquals(300L,service.confirmedForSubject(10L));
        assertEquals(0L,service.pendingReturnForSubject(10L));
    }

    @Test void changingMerchantDoesNotReleaseOldFundsAndRefundKeepsOriginalIdentity() {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L))
                .thenReturn(new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,600L,600L,0L));
        service.syncDetail(1L);
        when(config.platformMerchantNo()).thenReturn("new-platform");
        when(onboard.yeepayMerchantNo(10L)).thenReturn("new-receiver");
        assertEquals(0L,service.confirmedForSubject(10L));
        assertEquals(0L,service.pendingReturnForSubject(10L));
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        assertEquals(600L,service.pendingReturnForSubject(10L));
        service.syncDetail(1L);
        verify(channel).apply(argThat(r -> r.isReturn() && "platform".equals(r.merchantNo()) && "receiver".equals(r.receiverNo())));
        assertEquals(0L,service.confirmedForSubject(10L));
        assertEquals(0L,service.pendingReturnForSubject(10L));
    }

    @Test void oneDatabaseSlotPreventsASecondConcurrentClaim() throws Exception {
        var ready=new java.util.concurrent.CountDownLatch(1);
        var complete=new java.util.concurrent.CountDownLatch(1);
        when(channel.apply(any())).thenAnswer(call -> {
            ready.countDown();
            assertTrue(complete.await(10,java.util.concurrent.TimeUnit.SECONDS));
            return new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L);
        });
        var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=workers.submit(()->service.syncDetail(1L));
            assertTrue(ready.await(10,java.util.concurrent.TimeUnit.SECONDS));
            workers.submit(()->service.syncDetail(1L)).get(10,java.util.concurrent.TimeUnit.SECONDS);
            complete.countDown();
            first.get(10,java.util.concurrent.TimeUnit.SECONDS);
            verify(channel,times(1)).apply(any());
            verify(channel,never()).query(any());
            assertEquals(1,service.requestsForBatch(1L).size());
        } finally {
            complete.countDown();
            workers.shutdownNow();
        }
    }

    @Test void oneDatabaseSlotPreventsASecondConcurrentReturn() throws Exception {
        when(channel.apply(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","YP1","YPD1",null,900L,900L,0L));
        service.syncDetail(1L);
        jdbc.update("insert into promotion_dividend_adjustment(detail_id,yeepay_amount) values(1,300)");
        var ready=new java.util.concurrent.CountDownLatch(1);
        var complete=new java.util.concurrent.CountDownLatch(1);
        when(channel.apply(argThat(r -> r!=null && r.isReturn()))).thenAnswer(call -> {
            ready.countDown();
            assertTrue(complete.await(10,java.util.concurrent.TimeUnit.SECONDS));
            return new YeepayBalancePort.Result("SUCCESS","BACK1","BACKD1",null,600L,600L,0L);
        });
        var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=workers.submit(()->service.syncDetail(1L));
            assertTrue(ready.await(10,java.util.concurrent.TimeUnit.SECONDS));
            workers.submit(()->service.syncDetail(1L)).get(10,java.util.concurrent.TimeUnit.SECONDS);
            complete.countDown();
            first.get(10,java.util.concurrent.TimeUnit.SECONDS);
            verify(channel,times(2)).apply(any());
            verify(channel,never()).query(any());
            assertEquals(2,service.requestsForBatch(1L).size());
            assertEquals(300L,service.confirmedForSubject(10L));
        } finally {
            complete.countDown();
            workers.shutdownNow();
        }
    }
}
