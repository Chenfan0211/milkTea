package com.wuling.finance.service;

import com.wuling.finance.port.YeepayBalancePort;
import com.wuling.common.security.InternalFundsSigner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class StoredValueSettlementFundingIntegrationTest {
    private static final String SECRET="stored-value-test-secret-at-least-32-bytes";
    @Test
    void collectsMixedFundingAndReleasesReusedRefundLotOnlyAfterRealReturn() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:stored-funding-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        try (var connection = ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V127__stored_value_funding.sql"));
        }
        jdbc.execute("create table funding_subsidy(id bigint auto_increment primary key,subsidy_no varchar(64),biz_no varchar(64),subject_id bigint,channel varchar(16),payer_merchant_no varchar(64),amount bigint,confirmed_amount bigint,approved_by bigint,proof_no varchar(128),status varchar(16))");
        jdbc.execute("create table orders(id bigint primary key,order_no varchar(64))");
        jdbc.execute("create table biz_subject(id bigint primary key,subject_type varchar(32),deleted int default 0)");
        jdbc.execute("create table subject_account(id bigint primary key,subject_id bigint,available_balance bigint,deleted int default 0)");
        jdbc.execute("create table fund_recovery(subject_id bigint,receivable_amount bigint)");
        jdbc.execute("create table refund_dispatch_history(order_no varchar(64),review_status varchar(16))");
        jdbc.execute("create table balance_pay_intent(order_no varchar(64),status varchar(16),deleted int default 0)");
        jdbc.execute("create table split_snapshot(order_id bigint,promotion_completed_date date,deleted int default 0)");
        jdbc.execute("create table promotion_dividend_fund_request(id bigint, direction varchar(16), status varchar(16),channel_no varchar(128),fee_fen bigint,fee_budget_fen bigint,fee_posted int)");
        jdbc.execute("create table settlement_record(id bigint primary key,order_id bigint,order_no varchar(64),subject_id bigint,amount bigint,status varchar(16),fund_channel varchar(16),deleted int default 0)");
        jdbc.execute("create table stored_value_txn(id bigint primary key,biz_no varchar(64),operation_type varchar(16),status varchar(16))");
        jdbc.execute("create table payment(order_no varchar(64),biz_type varchar(16),deleted int default 0,standard_status varchar(16),channel varchar(16),transaction_id varchar(64),amount bigint)");
        try (var connection = ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V129__stored_value_funding_integrity.sql"));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V133__stored_value_fee_budget.sql"));
        }
        jdbc.update("insert into biz_subject(id,subject_type) values(1,'PLATFORM'),(2,'PROMOTER')");
        jdbc.update("insert into subject_account(id,subject_id,available_balance) values(1,1,1000)");
        jdbc.update("insert into orders values(1,'ORDER1'),(2,'ORDER2'),(3,'LEGACY')");
        jdbc.update("insert into stored_value_txn values(1,'PAY:ORDER1','PAY','SUCCESS'),(2,'REFUND:ORDER1','REFUND','SUCCESS'),(3,'PAY:ORDER2','PAY','SUCCESS')");
        jdbc.update("insert into payment(order_no,biz_type,standard_status,channel,transaction_id,amount) values('CZW','STORED_VALUE','PAID','WXPAY','TXW',60),('CZY','STORED_VALUE','PAID','YEEPAY','TXY',40)");
        jdbc.update("insert into stored_value_funding_lot(id,user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(1,8,'CZW','WXPAY','TXW','WX',60,0),(2,8,'CZY','YEEPAY','TXY','M',40,0)");
        jdbc.update("insert into stored_value_recharge_collect(source_no,status,merchant_no,amount,channel_no,detail_no) values('CZY','SUCCESS','M',40,'COL','DETAIL')");
        jdbc.update("insert into stored_value_funding_use(id,pay_txn_id,lot_id,amount) values(1,1,1,60),(2,1,2,40)");
        jdbc.update("insert into settlement_record(id,order_id,order_no,subject_id,amount,status,fund_channel) values(1,1,'ORDER1',1,40,'SETTLED','STORED_VALUE'),(2,1,'ORDER1',2,60,'SETTLED','STORED_VALUE'),(3,3,'LEGACY',2,10,'SETTLED','STORED_VALUE')");
        var config = mock(YeepayConfigReader.class);
        when(config.platformMerchantNo()).thenReturn("M");
        when(config.wxMerchantNo()).thenReturn("WX");
        var onboard = mock(MerchantOnboardService.class);
        when(onboard.isOnboarded(2L)).thenReturn(true);
        when(onboard.yeepayMerchantNo(2L)).thenReturn("RECEIVER");
        var funding = new StoredValueSettlementFundingService(jdbc, config, onboard);
        assertEquals(36, funding.confirmedNet(2,"WXPAY"));
        assertEquals(0, funding.confirmedNet(2,"YEEPAY"));
        assertEquals(34, funding.unconfirmedNet(2));
        assertEquals(List.of(new StoredValueSettlementFundingService.ChannelNet("WXPAY",60,24),
                new StoredValueSettlementFundingService.ChannelNet("YEEPAY",40,16),
                new StoredValueSettlementFundingService.ChannelNet("UNKNOWN",0,0)), funding.confirmedOrderNet(1));

        var port = mock(YeepayBalancePort.class);
        when(port.available()).thenReturn(true);
        when(port.returnAvailable()).thenReturn(true);
        when(port.apply(any())).thenReturn(YeepayBalancePort.Result.processing("timeout"));
        var ledger = mock(LedgerService.class);
        var job = new StoredValueSettlementTransferJob(jdbc, funding, port, config, onboard, new DataSourceTransactionManager(ds), ledger);
        // 未配置真实手续费上限时，尚不可实际发送新划转。
        job.process(1);
        verify(port,never()).apply(any());
        job.setMaxFeeFen(1);
        jdbc.update("insert into balance_pay_intent(order_no,status) values('ORDER1','REVIEW')");
        assertEquals(0,funding.confirmedNet(2,"WXPAY"));
        job.process(1);
        verify(port,never()).apply(any());
        jdbc.update("delete from balance_pay_intent where order_no='ORDER1'");
        job.process(1);
        verify(port).apply(argThat(r -> r.amountFen() == 24 && !r.isReturn()));
        assertEquals(1L,jdbc.queryForObject("select fee_budget_fen from stored_value_fund_transfer where operation='PAY'",Long.class));
        assertEquals(0, funding.confirmedNet(2,"YEEPAY"));
        var request = jdbc.queryForObject("select request_no from stored_value_fund_transfer where operation='PAY'", String.class);
        when(port.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","B1","D1",null,25L,24L,1L));
        job.process(1);
        verify(port).query(argThat(r -> r.requestNo().equals(request)));
        assertEquals(24, funding.confirmedNet(2,"YEEPAY"));
        verify(ledger).post(argThat(p -> p.changeAmount() == -1));

        // 已经真实归集的旧商编本金不能因平台配置变更退回。
        when(config.platformMerchantNo()).thenReturn("NEW_PLATFORM");
        job.process(1);
        verify(port, never()).apply(argThat(r -> r.isReturn()));
        assertEquals(0, funding.confirmedNet(2,"YEEPAY"));
        assertEquals(40, funding.confirmedOrderNet(1).stream().filter(c -> c.channel().equals("YEEPAY")).findFirst().orElseThrow().paid());
        when(config.platformMerchantNo()).thenReturn("M");
        when(onboard.yeepayMerchantNo(2L)).thenReturn("NEW_RECEIVER");
        job.process(1);
        assertTrue(funding.hasPendingReturnForSubject(2L));
        assertEquals(0, funding.confirmedNet(2,"YEEPAY"));
        verify(port, never()).apply(argThat(r -> r.isReturn()));
        when(onboard.yeepayMerchantNo(2L)).thenReturn("RECEIVER");

        // 储值退款先于结算冲正时，禁止再按旧账面可提现；退款批次可消费但待退回渠道资金。
        jdbc.update("update stored_value_funding_use set returned_amount=20 where id=2");
        jdbc.update("insert into stored_value_funding_return(refund_txn_id,use_id,amount,source_epoch) values(2,2,20,1)");
        jdbc.update("insert into stored_value_funding_use(id,pay_txn_id,lot_id,amount,lot_epoch) values(3,3,2,20,1)");
        jdbc.update("insert into settlement_record(id,order_id,order_no,subject_id,amount,status,fund_channel) values(4,2,'ORDER2',2,18,'SETTLED','STORED_VALUE'),(8,2,'ORDER2',1,2,'SETTLED','STORED_VALUE')");
        assertEquals(0, funding.confirmedNet(2,"WXPAY"));
        assertEquals(0, funding.confirmedNet(2,"YEEPAY"));
        jdbc.update("update settlement_record set amount=32 where id=1");
        jdbc.update("update settlement_record set amount=48 where id=2");
        job.process(1);
        verify(port).apply(argThat(r -> r.amountFen() == 12 && r.isReturn() && request.equals(r.originalRequestNo()) && "D1".equals(r.originalDetailNo())));
        assertEquals(12, funding.confirmedNet(2,"YEEPAY"));
        assertEquals(0, jdbc.queryForObject("select released from stored_value_funding_return", Integer.class));
        when(port.query(any())).thenReturn(new YeepayBalancePort.Result("SUCCESS","B2","D2",null,13L,12L,1L));
        job.process(1);
        job.process(1);
        assertEquals(1, jdbc.queryForObject("select released from stored_value_funding_return", Integer.class));
        assertNotNull(jdbc.queryForObject("select release_version from stored_value_funding_return", Long.class));
        assertNotNull(jdbc.queryForObject("select release_evidence_no from stored_value_funding_return", String.class));
        assertEquals(11, funding.confirmedNet(2,"YEEPAY"));
        assertEquals(20, funding.confirmedOrderNet(2).stream().filter(c -> c.channel().equals("YEEPAY")).findFirst().orElseThrow().paid());
        jdbc.update("insert into refund_dispatch_history values('ORDER1','CONFLICT')");
        assertEquals(0L,funding.confirmedYeepayOrderNet(2,"M").paid());
        assertTrue(funding.hasPendingReturnForSubject(2L));
        jdbc.update("delete from refund_dispatch_history where order_no='ORDER1'");
        // 已释放批次的历史渠道归还证据若后来反转，复用该批本金的新订单须同步停止资金支出。
        jdbc.update("update stored_value_fund_transfer set status='REVIEW',error_message='原成功资金凭证反转或不一致' where order_id=1 and operation='RETURN'");
        assertEquals(0L,funding.confirmedYeepayOrderNet(2,"M").paid());
        assertTrue(funding.hasPendingReturnForSubject(2L));
        job.process(2);
        verify(port,never()).apply(argThat(r->!r.isReturn() && r.amountFen()==18));
        jdbc.update("update stored_value_fund_transfer set status='SUCCESS',error_message=null where order_id=1 and operation='RETURN'");
        job.process(2);
        verify(port).apply(argThat(r -> !r.isReturn() && r.amountFen() == 18));

        // 充值仅归集了一部分时，之前的消费退款仍占用实收本金，直至原资金确实退回。
        jdbc.update("insert into orders values(4,'EARLIER'),(5,'LATER')");
        jdbc.update("insert into stored_value_txn values(4,'PAY:EARLIER','PAY','SUCCESS'),(5,'PAY:LATER','PAY','SUCCESS'),(6,'REFUND:EARLIER','REFUND','SUCCESS')");
        jdbc.update("insert into payment(order_no,biz_type,standard_status,channel,transaction_id,amount) values('CZPART','STORED_VALUE','PAID','YEEPAY','TXP',100)");
        jdbc.update("insert into stored_value_funding_lot(id,user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(3,8,'CZPART','YEEPAY','TXP','M',100,0)");
        jdbc.update("insert into stored_value_recharge_collect(source_no,status,merchant_no,amount,channel_no,detail_no) values('CZPART','SUCCESS','M',50,'COL2','DETAIL2')");
        jdbc.update("insert into stored_value_funding_use(id,pay_txn_id,lot_id,amount) values(4,4,3,50),(5,5,3,50)");
        jdbc.update("insert into settlement_record(id,order_id,order_no,subject_id,amount,status,fund_channel) values(5,5,'LATER',2,50,'SETTLED','STORED_VALUE')");
        assertEquals(0, funding.confirmedOrderNet(5).stream().filter(c -> c.channel().equals("YEEPAY")).findFirst().orElseThrow().paid());
        jdbc.update("update stored_value_funding_use set returned_amount=50 where id=4");
        jdbc.update("insert into stored_value_funding_return(refund_txn_id,use_id,amount,source_epoch) values(6,4,50,1)");
        assertEquals(0, funding.confirmedOrderNet(5).stream().filter(c -> c.channel().equals("YEEPAY")).findFirst().orElseThrow().paid());
        jdbc.update("update stored_value_funding_return set released=1 where refund_txn_id=6");
        assertEquals(50, funding.confirmedOrderNet(5).stream().filter(c -> c.channel().equals("YEEPAY")).findFirst().orElseThrow().paid());

        // 负向平台金额不抹去已经收实的用户交易本金。
        jdbc.update("insert into orders values(6,'SUBSIDY')");
        jdbc.update("insert into stored_value_txn values(7,'PAY:SUBSIDY','PAY','SUCCESS')");
        jdbc.update("insert into payment(order_no,biz_type,standard_status,channel,transaction_id,amount) values('CZSUB','STORED_VALUE','PAID','WXPAY','TXS',100)");
        jdbc.update("insert into stored_value_funding_lot(id,user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(4,8,'CZSUB','WXPAY','TXS','WX',100,0)");
        jdbc.update("insert into stored_value_funding_use(pay_txn_id,lot_id,amount) values(7,4,100)");
        jdbc.update("insert into settlement_record(id,order_id,order_no,subject_id,amount,status,fund_channel) values(6,6,'SUBSIDY',1,-100,'SETTLED','STORED_VALUE'),(7,6,'SUBSIDY',2,200,'SETTLED','STORED_VALUE')");
        List<Map<String,Object>> audit = funding.auditOrder(6);
        assertEquals(100L, audit.stream().filter(r -> r.get("subjectId").equals(2L)).findFirst().orElseThrow().get("wxConfirmedAmount"));
        assertEquals(100L, audit.stream().filter(r -> r.get("subjectId").equals(2L)).findFirst().orElseThrow().get("pendingAmount"));
        jdbc.update("insert into funding_subsidy(subsidy_no,biz_no,subject_id,channel,payer_merchant_no,amount,confirmed_amount,approved_by,proof_no,status) values('S1','SUBSIDY',2,'WXPAY','WX',100,70,1,'proof','CONFIRMED')");
        assertEquals(170L, funding.auditOrder(6).stream().filter(r -> r.get("subjectId").equals(2L)).findFirst().orElseThrow().get("wxConfirmedAmount"));

        // 同一经营者的实划金额合计未变，但退款把目标从原商编改到了另一真实出资商编，必须先旧商编退回。
        jdbc.update("insert into orders values(7,'MERCHANT-SWITCH')");
        jdbc.update("insert into stored_value_txn values(8,'PAY:MERCHANT-SWITCH','PAY','SUCCESS'),(9,'REFUND:MERCHANT-SWITCH','REFUND','SUCCESS')");
        jdbc.update("insert into payment(order_no,biz_type,standard_status,channel,transaction_id,amount,fund_merchant_no) values('CZOLD','STORED_VALUE','PAID','YEEPAY','TXO',10,'OLD'),('CZNEW','STORED_VALUE','PAID','YEEPAY','TXN',10,'M')");
        jdbc.update("insert into stored_value_funding_lot(id,user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(5,8,'CZOLD','YEEPAY','TXO','OLD',10,10),(6,8,'CZNEW','YEEPAY','TXN','M',10,0)");
        jdbc.update("insert into stored_value_recharge_collect(source_no,status,merchant_no,amount,channel_no,detail_no) values('CZOLD','SUCCESS','OLD',10,'BO','DO'),('CZNEW','SUCCESS','M',10,'BN','DN')");
        jdbc.update("insert into stored_value_funding_use(id,pay_txn_id,lot_id,amount,returned_amount) values(20,8,5,10,10),(21,8,6,10,0)");
        jdbc.update("insert into stored_value_funding_return(refund_txn_id,use_id,amount,source_epoch) values(9,20,10,1)");
        jdbc.update("insert into settlement_record(id,order_id,order_no,subject_id,amount,status,fund_channel) values(9,7,'MERCHANT-SWITCH',2,10,'SETTLED','STORED_VALUE')");
        jdbc.update("insert into stored_value_fund_transfer(settlement_id,order_id,subject_id,request_no,parent_merchant_no,merchant_no,receiver_no,operation,amount,status,channel_no,detail_no,debited_amount,credited_amount,fee_amount,fee_budget_fen) values(9,7,2,'OLD-PAY','OLD','OLD','RECEIVER','PAY',10,'SUCCESS','OLD-B','OLD-D',10,10,0,1)");
        assertEquals(10L,funding.auditOrder(7).get(0).get("pendingReturnAmount"));
        job.process(7);
        verify(port).apply(argThat(r->r.isReturn() && r.amountFen()==10 && "OLD".equals(r.merchantNo()) && "OLD-PAY".equals(r.originalRequestNo())));
        assertEquals(0,jdbc.queryForObject("select released from stored_value_funding_return where refund_txn_id=9",Integer.class));
    }

    @Test
    void refusesUnknownOrMismatchedCollectionReceipt() {
        var correct = Map.of("status","SUCCESS", "details", List.of(Map.of("ledgerNo","M", "amount","1.23", "status","SUCCESS", "divideDetailNo","D")));
        assertEquals("D", StoredValueRechargeCollectionService.matchedDetail(correct,"M",123));
        assertNull(StoredValueRechargeCollectionService.matchedDetail(correct,"M",124));
        assertNull(StoredValueRechargeCollectionService.matchedDetail(correct,"OTHER",123));
    }

    @Test
    void rechargeRetriesOnlyAfterConfirmedFailureAndRechecksOriginalMerchant() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:stored-collect-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table payment(order_no varchar(64),biz_type varchar(16),deleted int default 0,standard_status varchar(16),channel varchar(16),transaction_id varchar(64),amount bigint)");
        jdbc.execute("create table stored_value_order(order_no varchar(64),pay_status varchar(16),transaction_id varchar(64))");
        try (var connection = ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V127__stored_value_funding.sql"));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V129__stored_value_funding_integrity.sql"));
        }
        jdbc.update("insert into stored_value_order values('CZ1','PAID','TX1')");
        jdbc.update("insert into payment(order_no,biz_type,standard_status,channel,transaction_id,amount,fund_merchant_no) values('CZ1','STORED_VALUE','PAID','YEEPAY','TX1',100,'OLD')");
        jdbc.update("insert into stored_value_funding_lot(user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(1,'CZ1','YEEPAY','TX1','OLD',100,100)");
        jdbc.update("insert into stored_value_recharge_collect(source_no,status) values('CZ1','AWAITING_CLEARING')");
        var config = mock(YeepayConfigReader.class);
        when(config.platformMerchantNo()).thenReturn("OLD");
        var builder = RestClient.builder().baseUrl("http://localhost");
        var channel = MockRestServiceServer.bindTo(builder).build();
        var service = new StoredValueRechargeCollectionService(jdbc,builder.build(),config,new DataSourceTransactionManager(ds),"yeepay");
        ReflectionTestUtils.setField(service,"callbackSecret",SECRET);
        String clearing = "http://localhost/internal/yeepay/stored-value/clearing/query";
        String apply = "http://localhost/internal/yeepay/divide";
        String query = "http://localhost/internal/yeepay/divide/query";
        channel.expect(requestTo(clearing)).andRespond(signedSuccess("{\"confirmed\":true,\"availableAmount\":99}", MediaType.APPLICATION_JSON));
        channel.expect(requestTo(apply)).andRespond(signedSuccess("{\"status\":\"FAIL\",\"details\":[]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1");
        channel.verify(); channel.reset();
        String firstRequest = jdbc.queryForObject("select request_no from stored_value_recharge_collect where source_no='CZ1'",String.class);
        assertEquals("PROCESSING",jdbc.queryForObject("select status from stored_value_recharge_collect where source_no='CZ1'",String.class));
        due(jdbc);
        channel.expect(requestTo(query)).andExpect(jsonPath("$.divideRequestId").value(firstRequest))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"FAIL\",\"details\":[]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1");
        channel.verify(); channel.reset();
        assertEquals("REVIEW",jdbc.queryForObject("select status from stored_value_recharge_collect_request where request_no=?",String.class,firstRequest));
        // 顶层 FAIL 且明细为空、商编不匹配均不能证明未实际归集；查原号直到精确的失败明细。
        due(jdbc);
        channel.expect(requestTo(query)).andExpect(jsonPath("$.divideRequestId").value(firstRequest))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"FAIL\",\"details\":[{\"ledgerNo\":\"OTHER\",\"amount\":\"0.99\",\"status\":\"FAIL\"}]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1"); channel.verify(); channel.reset();
        assertEquals("REVIEW",jdbc.queryForObject("select status from stored_value_recharge_collect_request where request_no=?",String.class,firstRequest));
        due(jdbc);
        channel.expect(requestTo(query)).andExpect(jsonPath("$.divideRequestId").value(firstRequest))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"FAIL\",\"details\":[{\"ledgerNo\":\"OLD\",\"amount\":\"0.99\",\"status\":\"FAIL\"}]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1"); channel.verify(); channel.reset();
        assertEquals("FAIL",jdbc.queryForObject("select status from stored_value_recharge_collect_request where request_no=?",String.class,firstRequest));
        due(jdbc);
        channel.expect(requestTo(clearing)).andRespond(signedSuccess("{\"confirmed\":true,\"availableAmount\":99}", MediaType.APPLICATION_JSON));
        channel.expect(requestTo(apply)).andRespond(signedSuccess("{\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"OLD\",\"amount\":\"0.99\",\"status\":\"SUCCESS\",\"divideDetailNo\":\"D\"}]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1");
        channel.verify(); channel.reset();
        String secondRequest=jdbc.queryForObject("select request_no from stored_value_recharge_collect where source_no='CZ1'",String.class);
        assertEquals("PROCESSING",jdbc.queryForObject("select status from stored_value_recharge_collect where source_no='CZ1'",String.class));
        due(jdbc);
        channel.expect(requestTo(query)).andExpect(jsonPath("$.divideRequestId").value(secondRequest))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"uniqueDivideNo\":\"B\",\"details\":[{\"ledgerNo\":\"OLD\",\"amount\":\"0.99\",\"status\":\"SUCCESS\",\"divideDetailNo\":\"D\"}]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1"); channel.verify(); channel.reset();
        var summary = jdbc.queryForMap("select * from stored_value_recharge_collect where source_no='CZ1'");
        assertEquals("SUCCESS",summary.get("status"));
        assertEquals(99L,((Number)summary.get("amount")).longValue());
        assertNull(summary.get("receipt_fee_amount"));
        assertNotEquals(firstRequest,summary.get("request_no"));
        assertEquals(2,jdbc.queryForObject("select count(*) from stored_value_recharge_collect_request",Integer.class));
        // 配置更换后仍主动查原商户，明确反转不能重发或者删除旧凭证。
        when(config.platformMerchantNo()).thenReturn("NEW");
        due(jdbc);
        channel.expect(requestTo(query)).andExpect(jsonPath("$.merchantNo").value("OLD"))
                .andExpect(jsonPath("$.divideRequestId").value(summary.get("request_no")))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"FAIL\",\"details\":[]}",MediaType.APPLICATION_JSON));
        service.collect("CZ1");
        channel.verify();
        assertEquals("REVIEW",jdbc.queryForObject("select status from stored_value_recharge_collect where source_no='CZ1'",String.class));
        assertEquals("D",jdbc.queryForObject("select detail_no from stored_value_recharge_collect where source_no='CZ1'",String.class));
        assertEquals(2,jdbc.queryForObject("select count(*) from stored_value_recharge_collect_request",Integer.class));
    }

    private static void due(JdbcTemplate jdbc) {
        jdbc.update("update stored_value_recharge_collect set next_retry_at=?",java.time.LocalDateTime.now().minusMinutes(1));
        jdbc.update("update stored_value_recharge_collect_request set next_retry_at=?",java.time.LocalDateTime.now().minusMinutes(1));
    }

    @SuppressWarnings("unchecked")
    private static ResponseCreator signedSuccess(String content,MediaType type) {
        return request -> {
            ObjectMapper json=new ObjectMapper();
            String path=request.getURI().getPath();
            String sig=request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            var payload=json.readValue(((MockClientHttpRequest)request).getBodyAsString(),Map.class);
            assertTrue(InternalFundsSigner.verify(SECRET,path,payload,request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER),sig));
            var response=InternalFundsSigner.signedResponse(SECRET,path,sig,json.readValue(content,Map.class));
            return withSuccess(json.writeValueAsString(response),type).createResponse(request);
        };
    }
}
