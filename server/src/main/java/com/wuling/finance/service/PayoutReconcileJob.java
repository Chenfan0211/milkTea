package com.wuling.finance.service;

import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.port.PayoutPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 持久化提现任务：每笔仅首次提交，超时或进程恢复继续原通道查单。 */
@Component
public class PayoutReconcileJob {
    private static final Logger log = LoggerFactory.getLogger(PayoutReconcileJob.class);
    private final WithdrawalDispatchTaskService tasks;
    private final PayoutPort payoutPort;
    private final WithdrawalService withdrawalService;
    private final ObjectMapper json = new ObjectMapper();

    public PayoutReconcileJob(WithdrawalDispatchTaskService tasks, PayoutPort payoutPort, WithdrawalService withdrawals) {
        this.tasks = tasks;
        this.payoutPort = payoutPort;
        this.withdrawalService = withdrawals;
    }

    @Scheduled(cron = "${app.payout-reconcile.cron:0 */1 * * * ?}")
    public void reconcileProcessing() {
        for (Long id : tasks.due()) {
            try {
                WithdrawalDispatchTaskService.Claim claim = tasks.claim(id);
                if (claim != null) process(claim);
            } catch (RuntimeException e) {
                log.error("提现任务异常 id={}", id, e);
            }
        }
    }

    private void process(WithdrawalDispatchTaskService.Claim claim) {
        Withdrawal w = claim.withdrawal();
        try {
            if (claim.channel() == null || !claim.channel().equals(w.getPayoutChannel())
                    || (!"MOCK".equals(claim.channel()) && (claim.merchant() == null || claim.merchant().isBlank()))) {
                tasks.retry(claim, "原出款渠道或商编缺失");
                return;
            }
            if (claim.submit()) {
                PayoutPort.Payee payee;
                try {
                    payee = withdrawalService.verifyFirstDispatch(claim);
                } catch (com.wuling.common.exception.BusinessException e) {
                    withdrawalService.confirmNotSubmitted(claim,e.getMessage());
                    return;
                }
                PayoutPort.PayoutResult result = payoutPort.transfer(w.getWithdrawNo(),w.getAmount(),payee,"五零时光提现");
                if (result != null && !result.accepted()) {
                    withdrawalService.confirmNotSubmitted(claim,result.failReason());
                } else if (result != null) {
                    withdrawalService.recordSubmission(w.getWithdrawNo(),claim.channel(),result);
                }
                tasks.retry(claim, result == null ? "提交结果未知" : result.failReason());
                return;
            }
            PayoutPort.PayoutQueryResult result = queryOriginal(claim);
            verifyResult(claim,result);
            tasks.retry(claim, result == null ? "待渠道查单" : result.status());
        } catch (Exception e) {
            tasks.retry(claim,"待渠道核查");
            log.warn("提现结果待核查 no={}",w.getWithdrawNo(),e);
        }
    }

    @Scheduled(cron="${app.payout-terminal-audit.cron:15 */10 * * * ?}")
    public void auditTerminal() {
        for(Long id:tasks.auditDue()) {
            try {
                WithdrawalDispatchTaskService.Claim claim=tasks.claimTerminalAudit(id);
                if (claim==null) continue;
                boolean verified=false;
                boolean evidence=false;
                try {
                    if (claim.merchant()!=null && !claim.merchant().isBlank()) {
                        PayoutPort.PayoutQueryResult result=queryOriginal(claim);
                        evidence=result!=null && result.supported() && result.status()!=null && !result.status().isBlank();
                        verified=verifyResult(claim,result);
                    }
                } catch (Exception e) { log.warn("提现终态复查待核证 id={}",id,e); }
                tasks.completeTerminalAudit(claim,verified,evidence);
            } catch (RuntimeException e) { log.warn("提现终态复查任务领取或记录失败 id={}",id,e); }
        }
    }

    private PayoutPort.PayoutQueryResult queryOriginal(WithdrawalDispatchTaskService.Claim claim) throws com.fasterxml.jackson.core.JsonProcessingException {
        Withdrawal w=claim.withdrawal();
        String parent=null;
        if ("WXPAY".equals(claim.channel())) {
            if (w.getPayeeSnapshot()==null) return null;
            JsonNode snapshot=json.readTree(w.getPayeeSnapshot());
            String appId=snapshot.path("wxAppId").asText("");
            String fingerprint=snapshot.path("wxOpenidFingerprint").asText("");
            if (appId.isBlank() || fingerprint.isBlank()) {
                log.warn("原微信收款账户快照缺失，待财务核证 no={}",w.getWithdrawNo());
                return null;
            }
            return payoutPort.query(w.getWithdrawNo(),claim.merchant(),claim.channel(),null,appId,fingerprint);
        }
        if ("YEEPAY".equals(claim.channel()) && w.getPayeeSnapshot()!=null) {
            parent=json.readTree(w.getPayeeSnapshot()).path("yeepayParentMerchantNo").asText(null);
        }
        return parent==null || parent.isBlank()?payoutPort.query(w.getWithdrawNo(),claim.merchant(),claim.channel())
                :payoutPort.query(w.getWithdrawNo(),claim.merchant(),claim.channel(),parent);
    }

    private boolean verifyResult(WithdrawalDispatchTaskService.Claim claim,PayoutPort.PayoutQueryResult result) {
        if(result==null || !result.supported() || result.status()==null) return false;
        String no=claim.withdrawal().getWithdrawNo();
        return switch(result.status().toUpperCase(java.util.Locale.ROOT)) {
            case "SUCCESS" -> withdrawalService.confirmPaid(no,claim.channel(),result.amountFen(),result.actualReceivedFen(),result.feeFen(),result.providerSettlementNo());
            case "FAIL", "FAILED", "CLOSED", "SETTLE_FAIL" -> withdrawalService.confirmFailed(no,result.failReason(),claim.channel(),result.amountFen(),result.actualReceivedFen(),result.feeFen(),result.providerSettlementNo());
            default -> false;
        };
    }
}
