package com.wuling.marketing.service;

import com.wuling.marketing.entity.StoredValueTxn;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    private static StoredValueTxn txn(long id, String bizNo, long amount) {
        var txn = new StoredValueTxn();
        txn.setId(id); txn.setUserId(1L); txn.setBizNo(bizNo); txn.setAmount(amount);
        return txn;
    }
}
