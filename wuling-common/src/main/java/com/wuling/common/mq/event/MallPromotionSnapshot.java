package com.wuling.common.mq.event;

import java.io.Serializable;

/** 商城下单时冻结的归属和适用费率，金额均为分，比例为万分比。 */
public record MallPromotionSnapshot(
        Long ownerUserId, Long ownerSubjectId, int firstRateBps, int repeatRateBps,
        long regionReward, int platformMinBps, long ruleVersion,
        String firstIdentity, String repeatIdentity, String dividendTier,
        int buyerDiscountBps) implements Serializable {

    public boolean hasOwner() {
        return ownerUserId != null && ownerSubjectId != null;
    }

    public int rate(boolean firstOrder) {
        return hasOwner() ? (firstOrder ? firstRateBps : repeatRateBps) : 0;
    }
}
