package com.wuling.common.mq.event;

import java.math.BigInteger;

/** 商城资金计算使用整数分，所有乘除以整数精度完成。 */
public final class MallPromotionMath {
    private static final long BASIS_POINTS = 10_000L;

    private MallPromotionMath() { }

    public record Allocation(long supplier, long commission, long region, long platform) { }

    public static long floorRatio(long amount, long numerator, long denominator) {
        if (amount < 0 || numerator < 0 || denominator <= 0) {
            throw new IllegalArgumentException("无效金额或比例");
        }
        return BigInteger.valueOf(amount).multiply(BigInteger.valueOf(numerator))
                .divide(BigInteger.valueOf(denominator)).longValueExact();
    }

    public static long minimumRetention(long amount, int rateBps) {
        if (rateBps < 0 || rateBps > BASIS_POINTS || amount < 0) {
            throw new IllegalArgumentException("无效平台留存规则");
        }
        return BigInteger.valueOf(amount).multiply(BigInteger.valueOf(rateBps))
                .add(BigInteger.valueOf(BASIS_POINTS - 1)).divide(BigInteger.valueOf(BASIS_POINTS))
                .longValueExact();
    }

    public static long discountedPrice(long price, int discountBps) {
        if (discountBps < 0 || discountBps > BASIS_POINTS) {
            throw new IllegalArgumentException("无效折扣");
        }
        return floorRatio(price, discountBps, BASIS_POINTS);
    }

    public static boolean coversMinimum(long paid, long supplier, int retentionBps) {
        return supplier >= 0 && paid >= supplier && paid - supplier >= minimumRetention(paid, retentionBps);
    }

    public static Allocation allocate(long paid, long supplier, MallPromotionSnapshot rule, boolean firstOrder) {
        if (supplier < 0 || paid < 0 || rule.regionReward() < 0) {
            throw new IllegalArgumentException("无效订单金额");
        }
        int rate = rule.rate(firstOrder);
        if (rate < 0 || rate > BASIS_POINTS) throw new IllegalArgumentException("无效佣金费率");
        long budget = Math.max(0L, paid - supplier - minimumRetention(paid, rule.platformMinBps()));
        long region = rule.hasOwner() ? Math.min(rule.regionReward(), budget) : 0L;
        long commission = Math.min(floorRatio(paid, rate, BASIS_POINTS), budget - region);
        return new Allocation(supplier, commission, region, paid - supplier - region - commission);
    }

    /** 根据累计退款金额与累计退货供货成本，求应保留的佣金和奖励。 */
    public static Allocation remaining(long originalPaid, long originalCommission, long originalRegion,
                                       long remainingPaid, long remainingSupplier, int retentionBps) {
        if (originalPaid <= 0 || remainingPaid < 0 || remainingPaid > originalPaid || remainingSupplier < 0) {
            throw new IllegalArgumentException("无效退款累计金额");
        }
        long budget = Math.max(0L, remainingPaid - remainingSupplier - minimumRetention(remainingPaid, retentionBps));
        long region = Math.min(originalRegion - floorRatio(originalRegion, originalPaid - remainingPaid, originalPaid), budget);
        long commission = Math.min(originalCommission - floorRatio(originalCommission, originalPaid - remainingPaid, originalPaid), budget - region);
        return new Allocation(remainingSupplier, commission, region, remainingPaid - remainingSupplier - region - commission);
    }
}
