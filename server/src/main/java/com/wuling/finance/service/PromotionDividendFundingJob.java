package com.wuling.finance.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PromotionDividendFundingJob {
    private final PromotionDividendFundingService funding;

    public PromotionDividendFundingJob(PromotionDividendFundingService funding) { this.funding = funding; }

    @Scheduled(cron = "30 */5 * * * *", zone = "Asia/Shanghai")
    public void reconcile() {
        funding.syncOutstanding();
        funding.postPendingFees();
    }

    @Scheduled(cron = "45 */10 * * * *", zone = "Asia/Shanghai")
    public void recheckChannelEvidence() { funding.recheckConfirmed(); }
}
