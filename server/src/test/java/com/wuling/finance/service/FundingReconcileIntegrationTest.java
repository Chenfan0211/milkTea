package com.wuling.finance.service;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 以共享库资金字段执行完整巡检 SQL，验证稳定工单及未核证原请求的恢复。 */
class FundingReconcileIntegrationTest {
    @Test
    void scanAllFundingChecksAndDoNotDuplicateOrReopenAccountedFeeIncident() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:fund-scan-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create table reconcile_issue(id bigint auto_increment primary key,issue_type varchar(32),order_no varchar(64),system_value varchar(64),third_value varchar(64),diff_amount bigint,found_time datetime,status varchar(32),deleted int)");
        try(var conn=ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V131__funding_recovery_subsidy_audit.sql"));
            ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/V132__order_refund_recovery_integrity.sql"));
        }
        jdbc.execute("create table promotion_dividend_fund_request(id bigint auto_increment primary key,detail_id bigint,direction varchar(8),request_no varchar(64),status varchar(16),amount bigint,fee_fen bigint,fee_budget_fen bigint,fee_posted int,credit_fen bigint,channel_no varchar(64),create_time datetime,manual_check_requested int default 0)");
        jdbc.execute("create table promotion_dividend_detail(id bigint primary key,batch_id bigint,subject_id bigint,pending_credit_fen bigint,fund_next_retry_at datetime)");
        jdbc.execute("create table promotion_dividend_batch(id bigint primary key,stat_date date)");
        jdbc.execute("create table stored_value_fund_transfer(id bigint primary key,settlement_id bigint,order_id bigint,subject_id bigint,operation varchar(16),request_no varchar(64),amount bigint,status varchar(16),fee_amount bigint,fee_budget_fen bigint,fee_posted int,channel_no varchar(64),credited_amount bigint,created_at datetime,next_retry_at datetime)");
        jdbc.execute("create table stored_value_settlement_task(order_id bigint,next_retry_at datetime)");
        jdbc.execute("create table stored_value_recharge_collect_request(id bigint primary key,request_no varchar(64),source_no varchar(128),amount bigint,status varchar(16),created_at datetime,next_retry_at datetime)");
        jdbc.execute("create table stored_value_recharge_collect(source_no varchar(128),request_no varchar(64),status varchar(16),receipt_fee_amount bigint,fee_posted int,next_retry_at datetime)");
        jdbc.execute("create table stored_value_funding_lot(source_no varchar_ignorecase(128),source_channel varchar_ignorecase(16),amount bigint,transaction_id varchar_ignorecase(128),merchant_no varchar_ignorecase(64))");
        jdbc.execute("create table stored_value_settlement_fund(settlement_id bigint,source_key varchar(128),target_amount bigint,source_channel varchar(16),status varchar(16))");
        jdbc.execute("create table payment(order_no varchar_ignorecase(64),deleted int,channel varchar_ignorecase(16),biz_type varchar(32),standard_status varchar(16),fund_merchant_no varchar_ignorecase(64),transaction_id varchar_ignorecase(128),amount bigint)");
        jdbc.execute("create table settlement_record(id bigint primary key,order_id bigint,order_no varchar(64),deleted int,status varchar(16),fund_channel varchar(16),amount bigint,divide_status varchar(16),divide_merchant_no varchar(64),divide_receiver_no varchar(64),yeepay_divide_detail_no varchar(64))");
        jdbc.execute("create table withdrawal_dispatch_task(request_no varchar(64),amount bigint,state varchar(16),create_time datetime,next_retry_at datetime,last_error varchar(255))");
        jdbc.execute("create table withdrawal(withdraw_no varchar(64),deleted int,status varchar(16),amount bigint,payout_channel varchar(16),actual_received_amount bigint,fee bigint,provider_settlement_no varchar(128))");
        jdbc.execute("create table withdrawal_payout_conflict(id bigint primary key,gross_amount bigint,status varchar(16))");
        jdbc.execute("create table promotion_purchase_finance(order_no varchar(64),amount bigint,review_reason varchar(255))");
        jdbc.execute("create table promotion_refund_posting(refund_no varchar(64))");
        jdbc.execute("create table orders(id bigint primary key,promotion_settlement_refund_max_id bigint,paid_amount bigint,deleted int,status varchar(16),promotion_settlement_paid bigint,funding_settlement_paid bigint)");
        jdbc.execute("create table fund_settlement_included_refund(refund_no varchar(64) primary key,order_id bigint,amount bigint)");
        jdbc.execute("create table balance_pay_intent(order_no varchar(64),amount bigint,review_reason varchar(255),status varchar(32),deleted int)");
        jdbc.execute("create table fund_split_retry(order_id bigint,order_no varchar(64),attempt_count int,last_error varchar(255),next_retry_at datetime)");
        jdbc.execute("create table refund(id bigint primary key,order_id bigint,order_no varchar(64),refund_no varchar(64),amount bigint,deleted int,status varchar(16),complete_time datetime,apply_time datetime,dispatch_state varchar(16),dispatch_error varchar(255))");
        jdbc.execute("create table refund_dispatch_history(refund_no varchar(64),amount bigint,review_status varchar(16))");
        jdbc.execute("create table fund_flow(order_id bigint,biz_type varchar(32),biz_no varchar(64),deleted int)");
        jdbc.execute("create table split_snapshot(order_id bigint,deleted int,promotion_rule_version bigint,create_time datetime)");

        jdbc.update("insert into withdrawal_dispatch_task values('WD1',100,'REVIEW',current_timestamp,timestampadd(hour,1,current_timestamp),null)");
        jdbc.update("insert into promotion_dividend_fund_request(detail_id,direction,request_no,status,amount,fee_fen,fee_budget_fen,fee_posted,channel_no,create_time) values(1,'PAY','DIV1','SUCCESS',100,2,1,1,'BATCH1',current_timestamp)");
        var service=new FundingReconcileService(jdbc,mock(FundRecoveryService.class));
        assertEquals(2,service.scan());
        assertEquals(0,service.scan());
        String payout="FUND_REQUEST_UNKNOWN:PAYOUT:WD1";
        String fee="FUND_FEE_BUDGET_EXCEEDED:DIVIDEND:DIV1";
        assertTrue(service.outstanding(payout));
        assertFalse(service.outstanding(fee));
        assertTrue(service.requestRecheck(payout));
        assertEquals(1L,jdbc.queryForObject("select count(*) from withdrawal_dispatch_task where request_no='WD1' and next_retry_at<=current_timestamp",Long.class));
        jdbc.update("update reconcile_issue set status='RESOLVED' where funding_key=?",fee);
        assertEquals(0,service.scan());
        assertEquals("RESOLVED",jdbc.queryForObject("select status from reconcile_issue where funding_key=?",String.class,fee));
        jdbc.update("update promotion_dividend_fund_request set status='REVIEW' where request_no='DIV1'");
        assertTrue(service.outstanding(fee));

        // Both production collations are case-insensitive, but fund identities must match byte-for-byte.
        jdbc.update("insert into stored_value_funding_lot values('RECHARGE-EXACT','WXPAY',100,'TRADE-EXACT','MERCHANT1')");
        jdbc.update("insert into payment values('RECHARGE-EXACT',0,'wxpay','STORED_VALUE','PAID','MERCHANT1','TRADE-EXACT',100)");
        jdbc.update("insert into stored_value_funding_lot values('RECHARGE-MISMATCH','WXPAY',100,'TRADE-PREFIX-A','MERCHANT1')");
        jdbc.update("insert into payment values('RECHARGE-MISMATCH',0,'WXPAY','STORED_VALUE','PAID','MERCHANT1','TRADE-PREFIX-a',100)");
        assertFalse(service.outstanding("FUND_SOURCE_MISMATCH:RECHARGE_SOURCE:RECHARGE-EXACT"));
        assertTrue(service.outstanding("FUND_SOURCE_MISMATCH:RECHARGE_SOURCE:RECHARGE-MISMATCH"));
    }
}
