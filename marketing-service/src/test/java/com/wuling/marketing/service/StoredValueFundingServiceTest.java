package com.wuling.marketing.service;

import com.wuling.common.exception.BusinessException;
import com.wuling.marketing.entity.StoredValueOrder;
import com.wuling.marketing.entity.StoredValueTxn;
import com.wuling.marketing.mapper.StoredValueOrderMapper;
import com.wuling.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StoredValueFundingServiceTest {
    @Test
    void consumesLegacyBalanceThenVerifiedRechargesInFifoOrder() {
        var lots = List.of(new StoredValueFundingService.Lot(1, 15),
                new StoredValueFundingService.Lot(2, 60), new StoredValueFundingService.Lot(3, 40));
        assertEquals(List.of(new StoredValueFundingService.Portion(1, 15),
                new StoredValueFundingService.Portion(2, 60), new StoredValueFundingService.Portion(3, 5)),
                StoredValueFundingService.take(80, lots));
        assertThrows(IllegalStateException.class, () -> StoredValueFundingService.take(116, lots));
    }

    @Test
    void partialRefundRestoresSameLotsAndNeverExceedsPayment() {
        var unreturned = List.of(new StoredValueFundingService.Lot(3, 5),
                new StoredValueFundingService.Lot(2, 60), new StoredValueFundingService.Lot(1, 15));
        assertEquals(List.of(new StoredValueFundingService.Portion(3, 5),
                new StoredValueFundingService.Portion(2, 30)), StoredValueFundingService.take(35, unreturned));
        assertThrows(IllegalStateException.class, () -> StoredValueFundingService.take(81, unreturned));
    }

    @Test
    void migrationAndAtomicDebitRestoreExactRechargeLots() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:stored-lots-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        try (var connection = ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource(Path.of("..", "server", "src", "main", "resources", "db", "migration", "V127__stored_value_funding.sql")));
        }
        jdbc.execute("create table app_user(id bigint primary key,balance bigint)");
        jdbc.execute("create table stored_value_txn(id bigint primary key,biz_no varchar(64),user_id bigint,operation_type varchar(16),status varchar(16),amount bigint)");
        jdbc.update("insert into app_user values(1,115)");
        var service = new StoredValueFundingService(jdbc);
        tx.executeWithoutResult(s -> {
            service.recordRecharge(1,"CZW",60,"WXTX","WXPAY","M1");
            service.recordRecharge(1,"CZY",40,"YPTX","YEEPAY","M2");
            jdbc.update("insert into stored_value_txn values(1,'PAY:O1',1,'PAY','SUCCESS',80)");
            jdbc.update("update app_user set balance=balance-80 where id=1");
            service.recordPay(txn(1L,"PAY:O1",80));
        });
        assertEquals(80L, jdbc.queryForObject("select sum(amount) from stored_value_funding_use", Long.class));
        assertEquals(0L, jdbc.queryForObject("select remaining_amount from stored_value_funding_lot where source_no='CZW'", Long.class));
        assertEquals(35L, jdbc.queryForObject("select remaining_amount from stored_value_funding_lot where source_no='CZY'", Long.class));
        tx.executeWithoutResult(s -> {
            jdbc.update("update app_user set balance=balance+35 where id=1");
            service.recordRefund(txn(2L,"REFUND:O1:AS:1",35));
        });
        assertEquals(30L, jdbc.queryForObject("select remaining_amount from stored_value_funding_lot where source_no='CZW'", Long.class));
        assertEquals(40L, jdbc.queryForObject("select remaining_amount from stored_value_funding_lot where source_no='CZY'", Long.class));
        assertEquals(35L, jdbc.queryForObject("select sum(amount) from stored_value_funding_return", Long.class));
        assertEquals(1L, jdbc.queryForObject("select return_epoch from stored_value_funding_lot where source_no='CZY'", Long.class));
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> {
            jdbc.update("update app_user set balance=balance+46 where id=1");
            service.recordRefund(txn(3L,"REFUND:O1:AS:2",46));
        }));
        assertEquals(70L, jdbc.queryForObject("select balance from app_user where id=1", Long.class));
        assertEquals(70L, jdbc.queryForObject("select sum(remaining_amount) from stored_value_funding_lot", Long.class));
    }

    @Test
    void verifiedHistoricalDuplicateWithoutFundingLotNeverCreditsBalanceAgain() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:stored-legacy-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        try (var connection = ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource(Path.of("..", "server", "src", "main", "resources", "db", "migration", "V127__stored_value_funding.sql")));
        }
        jdbc.execute("create table payment(payment_no varchar(64) primary key,order_no varchar(64),biz_no varchar(64),biz_type varchar(32),amount bigint,channel varchar(16),transaction_id varchar(128),fund_merchant_no varchar(64),standard_status varchar(32),deleted int default 0)");

        var orderMapper = mock(StoredValueOrderMapper.class);
        var appUserMapper = mock(AppUserMapper.class);
        var service = new StoredValueService(null, null, orderMapper, null, appUserMapper);
        var funding = new StoredValueFundingService(jdbc);
        ReflectionTestUtils.setField(service, "fundingService", funding);

        var paid = new StoredValueOrder();
        paid.setId(1L);
        paid.setUserId(1L);
        paid.setOrderNo("CZ1");
        paid.setAmount(100L);
        paid.setPayStatus(StoredValueService.PAY_PAID);
        paid.setTransactionId("WX-TX");
        when(orderMapper.selectOne(any())).thenReturn(paid);

        // 仅营销订单的历史支付事实不足以确定旧通道；必须有匹配的已提交预支付凭证。
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        jdbc.update("insert into payment(payment_no,order_no,biz_no,biz_type,amount,channel,standard_status) values('PAY123','CZ1','CZ1','STORED_VALUE',100,'WXPAY','PAYING')");
        assertSame(paid, service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "YEEPAY", "M1"));
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "OTHER-TX", null, 100L, "WXPAY", "M1"));
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 101L, "WXPAY", "M1"));

        // trade 修复历史支付记录后，重复通知仍必须幂等；已知商编冲突则继续拦截。
        jdbc.update("update payment set standard_status='PAID',transaction_id='WX-TX',fund_merchant_no='M1'");
        assertSame(paid, service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M2"));
        assertEquals(0L, jdbc.queryForObject("select count(*) from stored_value_funding_lot", Long.class));

        // 旧支付单若存在冲突，不能采信恰好匹配的其中一笔。
        jdbc.update("insert into payment(payment_no,order_no,biz_no,biz_type,amount,channel,standard_status) values('PAY456','CZ1','CZ1','STORED_VALUE',100,'YEEPAY','PAYING')");
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        jdbc.update("delete from payment where payment_no='PAY456'");

        // 新版支付单没有来源批次是异常；即使已有匹配支付单也不能放行。
        jdbc.update("update payment set payment_no='CZPAY-CZ1'");
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        funding.recordRecharge(1L, "CZ1", 100L, "WX-TX", "WXPAY", "M1");
        assertSame(paid, service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M1"));
        jdbc.update("update payment set payment_no='PAY123',fund_merchant_no='M2'");
        assertThrows(BusinessException.class, () -> service.markPaid("CZ1", "WX-TX", null, 100L, "WXPAY", "M2"));
        assertEquals(100L, jdbc.queryForObject("select remaining_amount from stored_value_funding_lot where source_no='CZ1'", Long.class));
        verifyNoInteractions(appUserMapper);
        verify(orderMapper, never()).update(any(), any());
    }

    private static StoredValueTxn txn(long id, String bizNo, long amount) {
        var txn = new StoredValueTxn();
        txn.setId(id); txn.setUserId(1L); txn.setBizNo(bizNo); txn.setAmount(amount);
        return txn;
    }
}
