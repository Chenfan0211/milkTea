package com.wuling.finance.controller;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PromotionFinanceFundingStatusTest {
    @Test
    void reportsOnlyConfirmedYeepayFundingAndUnconfirmedRemainder() {
        Map<String, Object> row = detail("SETTLED");
        PromotionFinanceController.applyFundingStatus(row, 250, 0);
        assertEquals(250L, row.get("yeepayConfirmedAmount"));
        assertEquals(150L, row.get("pendingChannelAmount"));
        assertEquals("PENDING_CHANNEL", row.get("fundingStatus"));
    }

    @Test
    void pendingReversalIsVisibleAndUnsettledBatchCannotBeReleased() {
        Map<String, Object> row = detail("ADJUSTMENT_PENDING");
        PromotionFinanceController.applyFundingStatus(row, 500, 80);
        assertEquals(300L, row.get("yeepayConfirmedAmount"));
        assertEquals(500L, row.get("pendingChannelAmount"));
        assertEquals(80L, row.get("pendingReturnAmount"));
        assertEquals("RETURN_PENDING", row.get("fundingStatus"));
    }

    private Map<String, Object> detail(String status) {
        return new HashMap<>(Map.of("status", status, "wxAmount", 100L,
                "yeepayAmount", 300L, "otherAmount", 100L, "amount", 500L));
    }
}
