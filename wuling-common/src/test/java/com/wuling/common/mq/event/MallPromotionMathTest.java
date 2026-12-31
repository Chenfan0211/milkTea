package com.wuling.common.mq.event;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MallPromotionMathTest {
    private static MallPromotionSnapshot rule(int first, int repeat, long region) {
        return new MallPromotionSnapshot(1L, 10L, first, repeat, region, 500, 1L, "TEST", "TEST", "NONE", 10000);
    }

    @Test void allElevenFeeRowsConservePaidAmount() {
        int[][] rows = {{1500,500,0},{2000,500,0},{2000,200,50},{2000,300,40},{2000,400,30},
                {2000,500,20},{0,0,0},{1000,200,0},{1500,300,0},{2000,500,0},{0,0,0}};
        for (int[] row : rows) for (boolean first : new boolean[]{true,false}) {
            var a = MallPromotionMath.allocate(10000,4500,rule(row[0],row[1],row[2]),first);
            assertEquals(first ? row[0] : row[1],a.commission());
            assertEquals(row[2],a.region());
            assertEquals(10000,a.supplier()+a.platform()+a.commission()+a.region());
        }
    }

    @Test void marginCapPrioritizesRegionalRewardAndPlatform() {
        var a = MallPromotionMath.allocate(10000,8000,rule(2000,200,50),true);
        assertEquals(new MallPromotionMath.Allocation(8000,1450,50,500),a);
        assertFalse(MallPromotionMath.coversMinimum(100,96,500));
        assertEquals(1,MallPromotionMath.minimumRetention(1,500));
    }

    @Test void refundUsesActualSkuCostAndOriginalCommission() {
        assertEquals(new MallPromotionMath.Allocation(3500,1200,0,1300),
                MallPromotionMath.remaining(10000,2000,0,6000,3500,500));
        assertEquals(new MallPromotionMath.Allocation(0,0,0,0),
                MallPromotionMath.remaining(10000,2000,50,0,0,500));
    }

    @Test void noOwnerNeverReceivesCommissionOrReward() {
        var natural = new MallPromotionSnapshot(null,null,2000,500,50,500,1,null,null,null,10000);
        assertEquals(new MallPromotionMath.Allocation(4500,0,0,5500),MallPromotionMath.allocate(10000,4500,natural,true));
    }
}
