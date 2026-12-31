package com.wuling.finance.service;

import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.mapper.WithdrawalMapper;
import com.wuling.finance.port.PayoutPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** 审核事务创建任务，提交前先持久化在途状态。租约过期仅恢复查单。 */
@Service
public class WithdrawalDispatchTaskService {
    private final JdbcTemplate jdbc;
    private final WithdrawalMapper withdrawals;
    private final TransactionTemplate tx;

    public WithdrawalDispatchTaskService(JdbcTemplate jdbc, WithdrawalMapper withdrawals, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.withdrawals = withdrawals;
        this.tx = new TransactionTemplate(manager);
    }

    public void enqueue(Withdrawal w, PayoutPort.Payee payee) {
        jdbc.update("insert into withdrawal_dispatch_task(withdrawal_id,request_no,channel,merchant_no,amount,state) values(?,?,?,?,?,'READY')",
                w.getId(), w.getWithdrawNo(), payee.channel(), payee.yeepayMerchantNo(), w.getAmount());
    }

    public List<Long> due() {
        return jdbc.queryForList("select withdrawal_id from withdrawal_dispatch_task where state in ('READY','PROCESSING','REVIEW') and next_retry_at<=current_timestamp "
                + "and (lease_until is null or lease_until<=current_timestamp) order by next_retry_at,withdrawal_id limit 100", Long.class);
    }

    public record Claim(Withdrawal withdrawal, String token, boolean submit, String channel, String merchant, int attempt, LocalDateTime created) { }

    public Claim claim(long id) {
        return tx.execute(status -> {
            Withdrawal w = withdrawals.selectByIdForUpdate(id);
            if (w == null || !(WithdrawalService.APPROVED.equals(w.getStatus()) || WithdrawalService.PROCESSING.equals(w.getStatus()))) {
                // 不让历史孤立任务反复占满前100条。已知终态收敛，其余暂挂并保留人工核查线索。
                if (w != null && WithdrawalService.PAID.equals(w.getStatus())) terminal(id, WithdrawalService.PAID);
                else if (w != null && (WithdrawalService.REJECTED.equals(w.getStatus()) || WithdrawalService.FAILED.equals(w.getStatus()))) terminal(id,WithdrawalService.FAILED);
                else deferInvalid(id,"原提现单不存在或尚未批准");
                return null;
            }
            String token = UUID.randomUUID().toString();
            List<Claim> rows = jdbc.query("select state,channel,merchant_no,attempt_count,create_time from withdrawal_dispatch_task where withdrawal_id=? "
                    + "and state in ('READY','PROCESSING','REVIEW') and next_retry_at<=current_timestamp and (lease_until is null or lease_until<=current_timestamp) for update",
                    (rs,n) -> new Claim(w, token, "READY".equals(rs.getString(1)) && WithdrawalService.APPROVED.equals(w.getStatus()),
                            rs.getString(2),rs.getString(3),rs.getInt(4)+1,rs.getTimestamp(5).toLocalDateTime()), id);
            if (rows.isEmpty()) return null;
            Claim claim = rows.get(0);
            Long matching = jdbc.queryForObject("select count(*) from withdrawal_dispatch_task where withdrawal_id=? and request_no=? and amount=? and channel=?",Long.class,id,w.getWithdrawNo(),w.getAmount(),w.getPayoutChannel());
            if (matching == null || matching != 1L) {
                deferInvalid(id,"出款任务与原提现单号、金额或渠道不一致");
                return null;
            }
            jdbc.update("update withdrawal_dispatch_task set state='PROCESSING',claim_token=?,lease_until=?,attempt_count=attempt_count+1," + (claim.submit() ? "last_submit_at" : "last_query_at") + "=current_timestamp where withdrawal_id=?",
                    token, LocalDateTime.now().plusMinutes(10), id);
            if (WithdrawalService.APPROVED.equals(w.getStatus())) {
                w.setStatus(WithdrawalService.PROCESSING);
                withdrawals.updateById(w);
            }
            return claim;
        });
    }

    private void deferInvalid(long id,String reason) {
        jdbc.update("update withdrawal_dispatch_task set state='REVIEW',next_retry_at=?,last_error=?,lease_until=null,claim_token=null where withdrawal_id=? and state in ('READY','PROCESSING','REVIEW') and (lease_until is null or lease_until<=current_timestamp)",
                LocalDateTime.now().plusHours(1),reason,id);
    }

    /** 首次发送资格只能由仍持有领取租约的 worker 核证。 */
    boolean ownsFirstClaim(Claim claim) {
        if (claim == null || !claim.submit()) return false;
        return !jdbc.queryForList("select withdrawal_id from withdrawal_dispatch_task where withdrawal_id=? and claim_token=? and state='PROCESSING' "
                        + "and attempt_count=1 and last_submit_at is not null and lease_until>current_timestamp for update",
                claim.withdrawal().getId(),claim.token()).isEmpty();
    }

    public void retry(Claim claim, String error) {
        boolean review = claim.created().isBefore(LocalDateTime.now().minusHours(24));
        long minutes = review ? 60 : Math.min(30, 1L << Math.min(claim.attempt(), 5));
        jdbc.update("update withdrawal_dispatch_task set state=?,next_retry_at=?,lease_until=null,claim_token=null,last_error=? where withdrawal_id=? and claim_token=?",
                review ? "REVIEW" : "PROCESSING", LocalDateTime.now().plusMinutes(minutes),
                error == null || error.length() <= 255 ? error : error.substring(0,255), claim.withdrawal().getId(), claim.token());
    }

    public void terminal(long id, String state) {
        jdbc.update("update withdrawal_dispatch_task set state=?,lease_until=null,claim_token=null,last_error=null,next_retry_at=? where withdrawal_id=?", "PAID".equals(state) ? "SUCCESS" : "FAIL",LocalDateTime.now().plusHours(12),id);
    }

    /** 对有原始三方结算凭证的终态记录低频复查，不重新提交。 */
    public List<Long> auditDue() {
        return jdbc.queryForList("select t.withdrawal_id from withdrawal_dispatch_task t join withdrawal w on w.id=t.withdrawal_id "
                + "where t.state in ('SUCCESS','FAIL') and w.deleted=0 and w.status in ('PAID','FAILED') "
                + "and w.provider_settlement_no is not null and w.provider_settlement_no<>'' and t.channel in ('WXPAY','YEEPAY') "
                + "and t.next_retry_at<=current_timestamp and (t.lease_until is null or t.lease_until<=current_timestamp) "
                + "order by t.next_retry_at,t.withdrawal_id limit 50",Long.class);
    }

    public Claim claimTerminalAudit(long id) {
        return tx.execute(status -> {
            Withdrawal w=withdrawals.selectByIdForUpdate(id);
            if (w==null || !(WithdrawalService.PAID.equals(w.getStatus()) || WithdrawalService.FAILED.equals(w.getStatus()))
                    || w.getProviderSettlementNo()==null || w.getProviderSettlementNo().isBlank()) return null;
            String token=UUID.randomUUID().toString();
            var rows=jdbc.query("select channel,merchant_no,attempt_count,create_time from withdrawal_dispatch_task where withdrawal_id=? "
                            + "and request_no=? and amount=? and channel=? and state in ('SUCCESS','FAIL') and next_retry_at<=current_timestamp "
                            + "and (lease_until is null or lease_until<=current_timestamp) for update",
                    (rs,n)->new Claim(w,token,false,rs.getString(1),rs.getString(2),rs.getInt(3),rs.getTimestamp(4).toLocalDateTime()),
                    id,w.getWithdrawNo(),w.getAmount(),w.getPayoutChannel());
            if (rows.isEmpty()) {
                jdbc.update("update withdrawal_dispatch_task set next_retry_at=?,last_error='终态复查原任务身份不一致' where withdrawal_id=? "
                                + "and state in ('SUCCESS','FAIL') and (lease_until is null or lease_until<=current_timestamp)",LocalDateTime.now().plusHours(1),id);
                return null;
            }
            jdbc.update("update withdrawal_dispatch_task set claim_token=?,lease_until=?,last_query_at=current_timestamp where withdrawal_id=?",token,LocalDateTime.now().plusMinutes(10),id);
            return rows.get(0);
        });
    }

    public void completeTerminalAudit(Claim claim,boolean verified,boolean channelEvidenceObserved) {
        String error=verified?null:(channelEvidenceObserved?"终态复查渠道状态或金额凭证异常":"终态复查暂未取得渠道凭证");
        jdbc.update("update withdrawal_dispatch_task set claim_token=null,lease_until=null,last_error=?,next_retry_at=? "
                        + "where withdrawal_id=? and claim_token=? and state in ('SUCCESS','FAIL')",
                error,LocalDateTime.now().plusHours(verified?24:1),claim.withdrawal().getId(),claim.token());
    }
}
