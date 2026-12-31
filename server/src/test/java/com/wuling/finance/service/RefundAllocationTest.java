package com.wuling.finance.service;

import com.wuling.finance.entity.SettlementRecord;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RefundAllocationTest {
    @Test
    void tinyPartialRefundCannotRoundUpToAnEntireOrderOrCreateExtraCents() {
        var a=record(1L,500001L);
        var b=record(2L,499999L);
        var shares=LedgerService.proportionalRefundShares(List.of(a,b),1);
        assertEquals(1L,shares.get(1L));
        assertEquals(0L,shares.get(2L));
        var almostAll=LedgerService.proportionalRefundShares(List.of(a,b),999999L);
        assertEquals(999999L,almostAll.values().stream().mapToLong(Long::longValue).sum());
        assertTrue(almostAll.get(1L)<=a.getAmount());
        assertTrue(almostAll.get(2L)<=b.getAmount());
    }

    @Test
    void negativePlatformSubsidyAndMultiplePayeesConserveEachRefundToTheCent() {
        var platform=record(1L,-17L);
        var a=record(2L,50L);
        var b=record(3L,68L);
        var records=List.of(platform,a,b);
        for (long refund=1;refund<=101;refund++) {
            var shares=LedgerService.proportionalRefundShares(records,refund);
            assertEquals(refund,shares.values().stream().mapToLong(Long::longValue).sum());
            assertTrue(shares.get(1L)>=-17 && shares.get(1L)<=0);
            assertTrue(shares.get(2L)>=0 && shares.get(2L)<=50);
            assertTrue(shares.get(3L)>=0 && shares.get(3L)<=68);
        }
        assertEquals(-17L,LedgerService.proportionalRefundShares(records,101).get(1L));
        assertThrows(IllegalArgumentException.class,()->LedgerService.proportionalRefundShares(records,102));
    }

    private SettlementRecord record(long id,long amount) {
        SettlementRecord record=new SettlementRecord();record.setId(id);record.setAmount(amount);record.setStatus("SETTLED");return record;
    }
}
