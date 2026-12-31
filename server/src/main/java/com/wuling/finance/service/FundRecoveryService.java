package com.wuling.finance.service;

import com.wuling.common.api.ResultCode;
import com.wuling.common.api.PageResult;
import com.wuling.common.exception.BusinessException;
import com.wuling.finance.mapper.SubjectAccountMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 退款后的应收义务与真实渠道归还分别管理，经济回收只记一次账。 */
@Service
public class FundRecoveryService {
    private final JdbcTemplate jdbc;
    private final SubjectAccountMapper accounts;
    private final ObjectProvider<LedgerService> ledger;

    public FundRecoveryService(JdbcTemplate jdbc, SubjectAccountMapper accounts, ObjectProvider<LedgerService> ledger) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public long recoverDividend(String recoveryNo, String bizNo, long subjectId, long amountFen) {
        var account = accounts.selectBySubjectIdForUpdate(subjectId);
        long available = account == null || account.getAvailableBalance() == null ? 0 : account.getAvailableBalance();
        long recovered = Math.min(amountFen, Math.max(0, available));
        boolean created = create(recoveryNo, "PROMOTION_DIVIDEND", bizNo, null, null, subjectId, "MIXED",
                null, null, amountFen, recovered);
        if (!created) return Objects.requireNonNull(jdbc.queryForObject("select amount from fund_recovery_event where event_no=?",Long.class,"LOCAL:"+recoveryNo));
        if (recovered > 0) ledger.getObject().post(new LedgerService.Posting(subjectId, "PROMOTER", "ADJUST", -recovered,
                LedgerService.BUCKET_AVAILABLE, null, null, null, "PROMOTION_DIVIDEND", bizNo,
                LedgerService.SETTLE_SETTLED, "日分红退款冲正：实际扣回"));
        return recovered;
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void recordOrderRecovery(String recoveryNo, String refundNo, long orderId, long settlementId,
                                    long subjectId, String channel, String originalRequestNo, String originalDetailNo,
                                    long target, long recovered) {
        create(recoveryNo, "ORDER_REFUND", refundNo, orderId, settlementId, subjectId,
                channel == null ? "UNKNOWN" : channel, originalRequestNo, originalDetailNo, target, recovered);
    }

    @Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
    public void recordPromotionPurchaseRecovery(String recoveryNo,String orderNo,long platform,long target,long recovered) {
        create(recoveryNo,"PROMOTION_LEVEL_FEE",orderNo,null,null,platform,"MIXED",null,null,target,recovered);
    }

    private boolean create(String recoveryNo, String bizType, String bizNo, Long orderId, Long settlementId, long subjectId,
                           String channel, String originalRequest, String originalDetail, long target, long recovered) {
        if (target <= 0 || recovered < 0 || recovered > target || recoveryNo == null || recoveryNo.isBlank()
                || bizNo == null || bizNo.isBlank()) throw new IllegalArgumentException("退款追偿业务或金额非法");
        long open = target - recovered;
        int inserted = jdbc.update("insert ignore into fund_recovery(recovery_no,biz_type,biz_no,order_id,settlement_id,subject_id,channel,"
                        + "original_request_no,original_detail_no,target_amount,local_recovered_amount,receivable_amount,status) values(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                recoveryNo,bizType,bizNo,orderId,settlementId,subjectId,channel,originalRequest,originalDetail,target,recovered,open,
                open == 0 ? "RECOVERED" : "OPEN");
        Map<String,Object> saved = rowForUpdate(recoveryNo);
        if (!bizType.equals(saved.get("biz_type")) || !bizNo.equals(saved.get("biz_no"))
                || number(saved,"subject_id") != subjectId || number(saved,"target_amount") != target
                || !channel.equals(saved.get("channel"))) throw new IllegalStateException("退款追偿幂等参数不一致");
        if (inserted == 0) return false;
        addEvent("LOCAL:"+recoveryNo, recoveryNo, "LOCAL_RECOVERY", recovered, bizNo, null);
        if (open > 0) addEvent("OPEN:"+recoveryNo, recoveryNo, "RECEIVABLE", open, bizNo, null);
        return true;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void recordChannelReturn(String bizType,String bizNo,long subjectId,String requestNo,long confirmedFen) {
        List<Map<String,Object>> obligations = jdbc.queryForList("select * from fund_recovery where biz_type=? and biz_no=? and subject_id=? order by id for update",
                bizType,bizNo,subjectId);
        allocateChannelEvidence(obligations,requestNo,confirmedFen);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void recordChannelReturnForOrder(long orderId,long subjectId,String requestNo,long confirmedFen) {
        // The return belongs to its original settlement, including when one order has multiple roles for a subject.
        List<Map<String,Object>> obligations = jdbc.queryForList("select r.* from fund_recovery r where r.order_id=? and r.subject_id=? and exists(select 1 from stored_value_fund_transfer f where f.request_no=? and f.operation='RETURN' and f.status='SUCCESS' and f.settlement_id=r.settlement_id) order by r.id for update", orderId,subjectId,requestNo);
        allocateChannelEvidence(obligations,requestNo,confirmedFen);
    }

    private void allocateChannelEvidence(List<Map<String,Object>> obligations,String requestNo,long confirmedFen) {
        if (requestNo == null || requestNo.isBlank() || confirmedFen <= 0 || obligations.isEmpty()) return;
        Long existing = jdbc.queryForObject("select coalesce(sum(amount),0) from fund_recovery_event where event_type='CHANNEL_RETURN' and proof_no=?", Long.class,requestNo);
        long remaining = confirmedFen-Objects.requireNonNullElse(existing,0L);
        if (remaining<=0) return;
        for (Map<String,Object> claim : obligations) {
            long amount = Math.min(remaining, Math.max(0, number(claim,"target_amount")-number(claim,"channel_returned_amount")));
            if (amount == 0) continue;
            String recoveryNo = String.valueOf(claim.get("recovery_no"));
            if (addEvent("RETURN:"+requestNo+":"+number(claim,"id"), recoveryNo,"CHANNEL_RETURN",amount,requestNo,null)) {
                jdbc.update("update fund_recovery set channel_returned_amount=channel_returned_amount+?,version=version+1 where id=?", amount,number(claim,"id"));
                remaining -= amount;
            }
            if (remaining == 0) break;
        }
    }

    /** 只有有权财务人员持凭证确认后，才从仍可用的本地余额追偿。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Map<String,Object> recoverOutstanding(String recoveryNo,long amount,String proofNo,Long operatorId) {
        if (amount <= 0 || proofNo == null || proofNo.isBlank() || proofNo.strip().length() > 100 || operatorId == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"追偿金额、凭证编号和操作人必须有效");
        }
        proofNo=proofNo.strip();
        var current = jdbc.queryForList("select subject_id,biz_type from fund_recovery where recovery_no=?",recoveryNo);
        if (current.isEmpty()) throw new BusinessException(ResultCode.NOT_FOUND,"追偿义务不存在");
        long subject = number(current.get(0),"subject_id");
        boolean dividend="PROMOTION_DIVIDEND".equals(current.get(0).get("biz_type"));
        Long platform=null;
        if (dividend) {
            platform=jdbc.queryForObject("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1",Long.class);
            if (platform==null || accounts.selectBySubjectIdForUpdate(platform)==null) throw new BusinessException(ResultCode.BAD_REQUEST,"平台资金账户不存在");
        }
        var account = accounts.selectBySubjectIdForUpdate(subject);
        var row = rowForUpdate(recoveryNo);
        String eventNo = "MANUAL:"+number(row,"id")+":"+proofNo;
        var existing = jdbc.queryForList("select amount from fund_recovery_event where event_no=?",eventNo);
        if (!existing.isEmpty()) {
            if (number(existing.get(0),"amount") != amount) throw new BusinessException(ResultCode.BAD_REQUEST,"追偿凭证已用于其他金额");
            return row;
        }
        if (jdbc.update("insert ignore into fund_manual_recovery_proof(proof_no,recovery_no,amount,operator_id) values(?,?,?,?)",proofNo,recoveryNo,amount,operatorId)!=1) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"追偿凭证已经用于其他操作");
        }
        if (number(row,"receivable_amount") < amount || account == null || account.getAvailableBalance() == null
                || account.getAvailableBalance() < amount) throw new BusinessException(ResultCode.BAD_REQUEST,"待追偿或当前可用金额不足");
        String bizNo = String.valueOf(row.get("biz_no"));
        ledger.getObject().post(new LedgerService.Posting(subject, null, "ADJUST",-amount,LedgerService.BUCKET_AVAILABLE,null,null,null,
                dividend ? "PROMOTION_DIVIDEND" : "FUND_RECOVERY",bizNo,LedgerService.SETTLE_SETTLED,"财务核证追偿"));
        if (dividend) {
            ledger.getObject().post(new LedgerService.Posting(Objects.requireNonNull(platform),"PLATFORM","ADJUST",amount,
                    LedgerService.BUCKET_AVAILABLE,null,null,null,"PROMOTION_DIVIDEND",bizNo,LedgerService.SETTLE_SETTLED,"日分红实际追偿入账"));
        }
        if (!addEvent(eventNo,recoveryNo,"MANUAL_RECOVERY",amount,proofNo,operatorId)) throw new IllegalStateException("追偿凭证事件重复");
        long open = number(row,"receivable_amount")-amount;
        jdbc.update("update fund_recovery set local_recovered_amount=local_recovered_amount+?,receivable_amount=?,status=?,version=version+1 where recovery_no=?",
                amount,open,open == 0 ? "RECOVERED" : "OPEN",recoveryNo);
        return rowForUpdate(recoveryNo);
    }

    public boolean hasOpenRecovery(long subjectId) {
        Long count = jdbc.queryForObject("select count(*) from fund_recovery where subject_id=? and (receivable_amount>0 or channel_review_amount>0)", Long.class,subjectId);
        return count != null && count > 0;
    }

    public PageResult<Map<String,Object>> listOpen(long current,long size) {
        long page=Math.max(1,current), limit=Math.min(200,Math.max(1,size));
        String where=" from fund_recovery where receivable_amount>0 or channel_review_amount>0";
        long count=Objects.requireNonNullElse(jdbc.queryForObject("select count(*)"+where,Long.class),0L);
        long offset=page>count/limit+1?count:Math.multiplyExact(page-1,limit);
        return PageResult.of(jdbc.queryForList("select *"+where+" order by id limit ? offset ?",limit,offset),page,limit,count);
    }

    private Map<String,Object> rowForUpdate(String recoveryNo) {
        return jdbc.queryForMap("select * from fund_recovery where recovery_no=? for update",recoveryNo);
    }

    private boolean addEvent(String eventNo,String recoveryNo,String type,long amount,String proof,Long operator) {
        return jdbc.update("insert ignore into fund_recovery_event(event_no,recovery_no,event_type,amount,proof_no,operator_id) values(?,?,?,?,?,?)",
                eventNo,recoveryNo,type,amount,proof,operator) == 1;
    }

    private static long number(Map<String,Object> row,String key) {return row.get(key) instanceof Number n ? n.longValue() : 0L;}
}
