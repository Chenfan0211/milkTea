package com.wuling.finance.service;

import com.wuling.finance.port.YeepayBalancePort;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import com.wuling.common.mq.event.MallPromotionMath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 将已记账的日分红与实际易宝资金划转、跨日退款退回逐笔核对。 */
@Service
public class PromotionDividendFundingService {
    private static final Logger log = LoggerFactory.getLogger(PromotionDividendFundingService.class);
    private static final String CURRENT_TARGET = "coalesce((select a.yeepay_amount from promotion_dividend_adjustment a "
            + "where a.detail_id=d.id order by a.id desc limit 1),d.yeepay_amount)";
    private static final String MISSING_SUCCESS_PROOF="(channel_no is null or channel_no='' or detail_no is null or detail_no='' "
            + "or credit_fen is null or credit_fen<>amount or (direction='RETURN' and debit_fen is null) "
            + "or (debit_fen is not null and debit_fen<credit_fen) "
            + "or (fee_fen is not null and (fee_fen<0 or (debit_fen is not null and debit_fen-credit_fen<>fee_fen))))";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final YeepayConfigReader config;
    private final MerchantOnboardService onboard;
    private final YeepayBalancePort channel;
    private StoredValueSettlementFundingService storedValueFunding;
    private LedgerService ledger;
    private FundRecoveryService recoveries;
    private long maxFeeFen=-1L;

    public PromotionDividendFundingService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                           YeepayConfigReader config, MerchantOnboardService onboard,
                                           YeepayBalancePort channel) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.config = config;
        this.onboard = onboard;
        this.channel = channel;
    }

    @Autowired
    void setStoredValueFunding(StoredValueSettlementFundingService funding) { this.storedValueFunding = funding; }

    @Autowired
    void setLedger(LedgerService ledger) { this.ledger = ledger; }

    @Autowired
    void setRecoveries(FundRecoveryService recoveries) { this.recoveries = recoveries; }

    @Value("${app.yeepay.balance-divide-max-fee-fen:-1}")
    void setBalanceDivideMaxFeeFen(long maxFeeFen) { this.maxFeeFen=maxFeeFen; }

    /** 已确认且仍属于个人的净资金；未完成的退回先预留。同一日的旧调整不可重复计入。 */
    public long confirmedForDetail(long detailId) {
        List<Long> subjects=jdbc.queryForList("select subject_id from promotion_dividend_detail where id=?",Long.class,detailId);
        if (subjects.isEmpty()) return 0;
        String receiver=currentReceiver(subjects.get(0));
        if (!present(receiver) || !present(config.platformMerchantNo())) return 0;
        List<Map<String, Object>> rows = balances("d.id=?", detailId, receiver);
        return rows.isEmpty() ? 0 : confirmed(rows.get(0));
    }

    public long confirmedForSubject(long subjectId) {
        String receiver=currentReceiver(subjectId);
        if (!present(receiver) || !present(config.platformMerchantNo())) return 0;
        return balances("d.subject_id=?", subjectId, receiver).stream().mapToLong(this::confirmed).sum();
    }

    private String currentReceiver(long subjectId) { return onboard.isOnboarded(subjectId) ? onboard.yeepayMerchantNo(subjectId) : null; }

    public long pendingReturnForDetail(long detailId) {
        List<Map<String, Object>> rows = balances("d.id=?", detailId);
        if (rows.isEmpty()) return 0;
        return pendingReturn(rows.get(0));
    }

    /** 微信目标增额仅在原易宝归还及本地补账资金确认后释放。 */
    public long pendingReturnForSubject(long subjectId) {
        return balances("d.subject_id=?",subjectId).stream()
                .mapToLong(row -> Math.addExact(pendingReturn(row),number(row,"pending_credit_fen"))).sum();
    }

    private long pendingReturn(Map<String,Object> row) {
        // 已受理但尚未查询成功的 PAY 仍可能足额到账。若退款将目标改小或转至微信，
        // 必须连这部分敞口一起冻结，直到明确失败或真实成功并原路退回。
        long excess=Math.max(0L,Math.addExact(number(row,"net"),number(row,"pending_pay"))-number(row,"target"));
        return Math.max(Math.max(excess,number(row,"pending_return")),Math.max(number(row,"review_amount"),number(row,"missing_proof_amount")));
    }

    public List<Map<String, Object>> requestsForBatch(long batchId) {
        return jdbc.query("select f.* from promotion_dividend_fund_request f "
                + "join promotion_dividend_detail d on d.id=f.detail_id where d.batch_id=? order by f.id", (rs, i) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", rs.getLong("id"));
            value.put("detailId", rs.getLong("detail_id"));
            value.put("requestNo", rs.getString("request_no"));
            value.put("direction", rs.getString("direction"));
            value.put("amount", rs.getLong("amount"));
            value.put("status", rs.getString("status"));
            value.put("channelRef", rs.getString("channel_no"));
            value.put("channelDetailNo", rs.getString("detail_no"));
            value.put("originId", rs.getObject("origin_id", Long.class));
            value.put("debitFen", rs.getObject("debit_fen", Long.class));
            value.put("creditFen", rs.getObject("credit_fen", Long.class));
            value.put("feeFen", rs.getObject("fee_fen", Long.class));
            value.put("feePosted", rs.getBoolean("fee_posted"));
            value.put("feeError", rs.getString("fee_error_message"));
            value.put("failureReason", rs.getString("error_message"));
            value.put("updateTime", rs.getTimestamp("update_time"));
            return value;
        }, batchId);
    }

    private List<Map<String, Object>> balances(String where, long value) {
        return balances(where,value,null);
    }

    private List<Map<String, Object>> balances(String where, long value, String receiver) {
        String matchReceiver=receiver == null ? "" : " and receiver_no=? and merchant_no=?";
        String sql="select d.id," + CURRENT_TARGET + " as target, "
                + "d.pending_credit_fen,coalesce(f.net,0) as net,coalesce(f.cash_net,0) as cash_net,coalesce(f.pending_return,0) as pending_return,"
                + "coalesce(f.pending_pay,0) as pending_pay,"
                + "coalesce(f.missing_proof_amount,0) as missing_proof_amount,"
                + "coalesce(f.review_count,0) as review_count,coalesce(f.review_amount,0) as review_amount,b.status as batch_status, "
                + "(select count(*) from refund r join split_snapshot s on s.order_id=r.order_id join orders o on o.id=r.order_id "
                + "left join promotion_refund_posting p on CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) where s.promotion_completed_date=b.stat_date "
                + "and s.deleted=0 and r.deleted=0 and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) "
                + "or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) "
                + "and (r.status='REFUNDING' or (r.status='SUCCESS' and p.refund_no is null))) "
                + "+(select count(*) from refund_dispatch_history h join orders o on CAST(o.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) join split_snapshot s on s.order_id=o.id where h.review_status='CONFLICT' and s.deleted=0 and s.promotion_completed_date=b.stat_date) "
                + "+(select count(*) from balance_pay_intent i join orders o on o.order_no=i.order_no join split_snapshot s on s.order_id=o.id where i.status='REVIEW' and i.deleted=0 and s.deleted=0 and s.promotion_completed_date=b.stat_date) as pending_refund "
                + "from promotion_dividend_detail d join promotion_dividend_batch b on b.id=d.batch_id left join (select detail_id,"
                + "sum(case when status='SUCCESS' then case when direction='PAY' then amount else -amount end else 0 end) as net,"
                + "sum(case when status='SUCCESS'" + matchReceiver + " then case when direction='PAY' then coalesce(credit_fen,0) else -coalesce(debit_fen,amount) end "
                + "when status='FAIL' and direction='RETURN'" + matchReceiver + " then -coalesce(debit_fen,0) else 0 end) as cash_net,"
                + "sum(case when status in ('READY','PROCESSING') and direction='RETURN' then amount else 0 end) as pending_return,"
                + "sum(case when status in ('READY','PROCESSING') and direction='PAY' then amount else 0 end) as pending_pay,"
                + "sum(case when (status='SUCCESS' and " + MISSING_SUCCESS_PROOF + ") "
                + "or (status='FAIL' and direction='RETURN' and channel_no is not null and channel_no<>'' and debit_fen is null) then amount else 0 end) as missing_proof_amount,"
                + "sum(case when status='REVIEW' then 1 else 0 end) as review_count,"
                + "sum(case when status='REVIEW' then amount else 0 end) as review_amount "
                + "from promotion_dividend_fund_request group by detail_id) f on f.detail_id=d.id where " + where;
        return receiver==null ? jdbc.queryForList(sql,value) : jdbc.queryForList(sql,receiver,config.platformMerchantNo(),receiver,config.platformMerchantNo(),value);
    }

    private long confirmed(Map<String, Object> row) {
        if (!"SETTLED".equals(row.get("batch_status")) || number(row, "pending_refund") > 0L || number(row, "review_count") > 0L
                || number(row,"missing_proof_amount")>0L || number(row,"pending_credit_fen")>0L) return 0;
        return Math.max(0L, Math.min(number(row, "target"), number(row, "cash_net") - number(row, "pending_return")));
    }

    /** 处理一项未完成的资金请求，或领取本轮新差额。网络调用在事务提交后执行。 */
    public void syncDetail(long detailId) {
        Work work = transactions.execute(s -> claim(detailId));
        if (work == null) return;
        YeepayBalancePort.Result result;
        try {
            result = work.query() ? channel.query(work.request()) : channel.apply(work.request());
        } catch (Exception e) {
            result = YeepayBalancePort.Result.processing("资金请求通信结果未知");
        }
        if (result == null) result=YeepayBalancePort.Result.processing("资金请求响应缺失");
        if (work.query() && "NOT_FOUND".equals(result.status())
                && Boolean.TRUE.equals(transactions.execute(s -> reclaimMissing(detailId, work)))) {
            // 易宝查询明确不存在且过了原提交保护期，复用原商编/请求号和金额；绝不换新号。
            try { result = channel.apply(work.request()); }
            catch (Exception e) { result = YeepayBalancePort.Result.processing("资金请求补偿结果未知"); }
            if (result == null) result=YeepayBalancePort.Result.processing("资金补偿请求响应缺失");
            // 补偿请求未提交时仍保持原 PROCESSING，下一轮按原请求号核对。
        }
        YeepayBalancePort.Result evidence=result;
        transactions.executeWithoutResult(s -> storeResult(detailId,work,evidence));
    }

    private void storeResult(long detailId,Work work,YeepayBalancePort.Result result) {
        // 与其他领取/补发保持相同锁顺序。租约已移交时旧响应只能由新任务继续查证。
        Long batchId=jdbc.queryForObject("select batch_id from promotion_dividend_detail where id=?",Long.class,detailId);
        Map<String,Object> batch=jdbc.queryForMap("select * from promotion_dividend_batch where id=? for update",batchId);
        Map<String,Object> detail=jdbc.queryForMap("select * from promotion_dividend_detail where id=? for update",detailId);
        Map<String,Object> leased=jdbc.queryForMap("select * from promotion_dividend_fund_request where request_no=? for update",work.request().requestNo());
        if (!"PROCESSING".equals(leased.get("status")) || !work.claimToken().equals(string(leased,"claim_token"))) return;
        long attempts=number(leased,"attempt_count");
        LocalDateTime next=LocalDateTime.now().plusMinutes(Math.min(60, Math.max(1,attempts)));
        boolean terminal=false;
        if ("SUCCESS".equals(result.status())) {
            FeeEvidence fee=normalizedEvidence(result,work.request().amountFen());
            if (!present(result.channelNo()) || !present(result.detailNo()) || fee==null || work.request().isReturn() && fee.debit()==null) {
                jdbc.update("update promotion_dividend_fund_request set status='REVIEW',channel_no=?,detail_no=?,debit_fen=?,credit_fen=?,fee_fen=?,error_message=?,last_check_time=current_timestamp where id=?",
                        result.channelNo(),result.detailNo(),result.debitFen(),result.creditFen(),result.feeFen(),"渠道成功结果的金额或流水凭证不能核对",number(leased,"id"));
            } else {
                jdbc.update("update promotion_dividend_fund_request set status='SUCCESS',channel_no=?,detail_no=?,debit_fen=?,credit_fen=?,fee_fen=?,fee_error_message=?,error_message=null,last_check_time=current_timestamp where id=?",
                        result.channelNo(),result.detailNo(),fee.debit(),fee.credit(),fee.fee(),fee.fee()==null?"手续费凭证待核对":null,number(leased,"id"));
                if (work.request().isReturn() && recoveries!=null) {
                    recoveries.recordChannelReturn("PROMOTION_DIVIDEND","DIVIDEND:"+batch.get("stat_date"),number(detail,"subject_id"),work.request().requestNo(),fee.credit());
                }
            }
            terminal=true;
        } else if ("FAIL".equals(result.status()) || !work.query() && "UNAVAILABLE".equals(result.status())) {
            // 明确未成功的原请求才进入终态，退避后方可计算新差额。
            FeeEvidence failedFee=confirmedFailureFee(result);
            if ("FAIL".equals(result.status()) && (result.creditFen()!=null && result.creditFen()!=0L
                    || result.debitFen()!=null && result.debitFen()>0L && failedFee==null)) {
                jdbc.update("update promotion_dividend_fund_request set status='REVIEW',channel_no=?,detail_no=?,error_message='渠道失败结果的实际金额凭证不能核对',last_check_time=current_timestamp where id=?",
                        result.channelNo(),result.detailNo(),number(leased,"id"));
            } else {
                jdbc.update("update promotion_dividend_fund_request set status='FAIL',channel_no=?,detail_no=?,debit_fen=?,credit_fen=?,fee_fen=?,fee_error_message=?,error_message=?,last_check_time=current_timestamp where id=?",
                        result.channelNo(),result.detailNo(),failedFee==null?null:failedFee.debit(),failedFee==null?null:failedFee.credit(),failedFee==null?null:failedFee.fee(),
                        present(result.channelNo()) && failedFee==null?"失败费用凭证待核对":null,reason(result.error()),number(leased,"id"));
            }
            next=LocalDateTime.now().plusMinutes(5);
        } else {
            jdbc.update("update promotion_dividend_fund_request set error_message=?,last_check_time=current_timestamp where id=?",
                    reason(result.error()),number(leased,"id"));
        }
        jdbc.update("update promotion_dividend_fund_request set claim_token=null,lease_until=null,next_retry_at=? where id=?",next,number(leased,"id"));
        jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",terminal?LocalDateTime.now():next,detailId);
    }

    /** 外扣费用三项证据关系明确时，只用已证明的两项推导第三项；费用未知时暂停预算内新增划转。 */
    static FeeEvidence normalizedEvidence(YeepayBalancePort.Result result,long expected) {
        Long debit=result.debitFen(),credit=result.creditFen(),fee=result.feeFen();
        try {
            if (credit==null && debit!=null && fee!=null) credit=Math.subtractExact(debit,fee);
            if (credit==null || credit!=expected || debit!=null && debit<credit || fee!=null && fee<0) return null;
            if (debit!=null && fee==null) fee=debit-credit;
            else if (debit==null && fee!=null) debit=Math.addExact(credit,fee);
            else if (debit!=null && fee!=null && debit-credit!=fee) return null;
        } catch (ArithmeticException e) { return null; }
        return new FeeEvidence(debit,credit,fee);
    }

    record FeeEvidence(Long debit,Long credit,Long fee) { }

    private static FeeEvidence confirmedFailureFee(YeepayBalancePort.Result result) {
        if (!"FAIL".equals(result.status()) || !present(result.channelNo()) || !present(result.detailNo())
                || result.creditFen()==null || result.creditFen()!=0L || result.debitFen()==null || result.debitFen()<0L
                || result.feeFen()!=null && !result.feeFen().equals(result.debitFen())) return null;
        return new FeeEvidence(result.debitFen(),0L,result.debitFen());
    }

    private boolean reclaimMissing(long detailId, Work work) {
        YeepayBalancePort.Request request=work.request();
        boolean budgetLocked=lockPlatformBudget();
        Long batchId = jdbc.queryForObject("select batch_id from promotion_dividend_detail where id=?", Long.class, detailId);
        Map<String, Object> batch = jdbc.queryForMap("select * from promotion_dividend_batch where id=? for update", batchId);
        if (!request.isReturn() && (!"SETTLED".equals(batch.get("status")) || pendingRefund(batch))) return false;
        Map<String,Object> detail=jdbc.queryForMap("select subject_id from promotion_dividend_detail where id=? for update",detailId);
        List<Map<String,Object>> accounts = balances("d.id=?", detailId);
        if (accounts.isEmpty()) return false;
        Map<String, Object> account = accounts.get(0);
        if (number(account,"review_count")>0L || number(account,"missing_proof_amount")>0L) return false;
        long net = number(account, "net"), target = number(account, "target");
        // 若权益变化使原请求金额不再合适，只继续查单并等待核查，避免补发已回收的资金。
        if (request.isReturn()) {
            if (net - target < request.amountFen() || !channel.returnAvailable()) return false;
        } else if (!budgetLocked || maxFeeFen<0 || target - net < request.amountFen() || number(account,"pending_credit_fen")>0L || !channel.available()
                || !request.merchantNo().equals(config.platformMerchantNo()) || !request.receiverNo().equals(currentReceiver(number(detail,"subject_id")))
                || recoveries!=null && recoveries.hasOpenRecovery(number(detail,"subject_id"))
                || !sourceBudgetCovers(batch, request.merchantNo(), 0L)) {
            return false;
        }
        if (!request.isReturn()) {
            Map<String,Object> saved=jdbc.queryForMap("select fee_budget_fen from promotion_dividend_fund_request where request_no=?",request.requestNo());
            // 旧请求没有固化手续费上限或当前合同上限增加，仍以原号查询，不能在未知费用预算下重放。
            if (saved.get("fee_budget_fen")==null || number(saved,"fee_budget_fen")<maxFeeFen) return false;
        }
        LocalDateTime now = LocalDateTime.now();
        return jdbc.update("update promotion_dividend_fund_request set last_submit_time=? where request_no=? "
                + "and status='PROCESSING' and claim_token=? and last_submit_time<=?", now, request.requestNo(),work.claimToken(), now.minusMinutes(2)) == 1;
    }

    private Work claim(long detailId) {
        List<Long> batchIds = jdbc.queryForList("select batch_id from promotion_dividend_detail where id=?", Long.class, detailId);
        if (batchIds.isEmpty()) return null;
        boolean budgetLocked=lockPlatformBudget();
        // 日结算在同一个批次行锁下更新退款后的明细，领取时使用最新目标。
        Map<String, Object> batch = jdbc.queryForMap("select * from promotion_dividend_batch where id=? for update", batchIds.get(0));
        Map<String, Object> detail = jdbc.queryForMap("select d.*," + CURRENT_TARGET
                + " as target from promotion_dividend_detail d where d.id=? for update", detailId);
        jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",LocalDateTime.now().plusMinutes(10),detailId);
        List<Map<String, Object>> history = jdbc.queryForList("select * from promotion_dividend_fund_request "
                + "where detail_id=? order by id for update", detailId);
        for (Map<String, Object> prior : history) {
            if (List.of("READY","PROCESSING").contains(prior.get("status"))) {
                String token=UUID.randomUUID().toString();
                LocalDateTime now=LocalDateTime.now();
                int claimed=jdbc.update("update promotion_dividend_fund_request set status='PROCESSING',claim_token=?,lease_until=?,attempt_count=attempt_count+1 "
                        + "where id=? and status in ('READY','PROCESSING') and (lease_until is null or lease_until<=?)",
                        token,now.plusMinutes(2),number(prior,"id"),now);
                if (claimed!=1) return null;
                jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",now.plusMinutes(2),detailId);
                return new Work(request(prior, history),true,token);
            }
        }
        if (history.stream().anyMatch(r -> "REVIEW".equals(r.get("status")))) return null;
        Long unverified=jdbc.queryForObject("select count(*) from promotion_dividend_fund_request where detail_id=? and status='SUCCESS' and "
                + MISSING_SUCCESS_PROOF,Long.class,detailId);
        if (unverified!=null && unverified>0L) return null;
        long target = number(detail, "target"), net = history.stream().filter(this::success).mapToLong(this::signed).sum();
        if (target == net) {
            jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",LocalDateTime.now().plusDays(1),detailId);
            return null;
        }
        Long recentFail = jdbc.queryForObject("select count(*) from promotion_dividend_fund_request "
                + "where detail_id=? and status='FAIL' and update_time>=?", Long.class, detailId, LocalDateTime.now().minusMinutes(5));
        if (recentFail != null && recentFail > 0L) return null;
        if (target < net) {
            if (!List.of("SETTLED","ADJUSTMENT_PENDING").contains(batch.get("status"))) return null;
            if (!channel.returnAvailable()) return null;
            // 一次只归还一笔原交易，累计归还永远不超过该原明细的已确认金额。
            for (Map<String, Object> original : history) {
                if (!success(original) || !"PAY".equals(original.get("direction"))) continue;
                long originalId = number(original, "id");
                long returned = history.stream().filter(this::success).filter(r -> number(r, "origin_id") == originalId)
                        .mapToLong(r -> number(r, "amount")).sum();
                long available = number(original, "amount") - returned;
                if (available > 0) return insert(detailId, Math.min(available, net - target), original,
                        string(original, "parent_merchant_no"), string(original, "merchant_no"), string(original, "receiver_no"), number(batch,"target_revision"));
            }
            throw new IllegalStateException("日分红实账退回未找到可用原分账明细");
        }
        if (!"SETTLED".equals(batch.get("status")) || pendingRefund(batch)) return null;
        if (!budgetLocked || maxFeeFen<0L || !channel.available()) return null;
        String merchant = config.platformMerchantNo();
        long subjectId = number(detail, "subject_id");
        if (number(detail,"pending_credit_fen")>0L || recoveries!=null && recoveries.hasOpenRecovery(subjectId)) return null;
        if (!present(merchant) || !onboard.isOnboarded(subjectId)) return null;
        String receiver = onboard.yeepayMerchantNo(subjectId);
        if (!present(receiver) || !sourceBudgetCovers(batch, merchant, Math.addExact(target-net,maxFeeFen))) return null;
        // 历史已划转资金仍按原商编存续；商编或结算接收方变化须核证，不能直接补发。
        boolean otherPool=history.stream().anyMatch(r -> success(r) && "PAY".equals(r.get("direction")) &&
                (!merchant.equals(string(r,"merchant_no")) || !receiver.equals(string(r,"receiver_no")))
                && number(r,"amount")>history.stream().filter(this::success).filter(back -> number(back,"origin_id")==number(r,"id"))
                .mapToLong(back -> number(back,"amount")).sum());
        if (otherPool) return null;
        return insert(detailId, target - net, null, merchant, merchant, receiver,number(batch,"target_revision"));
    }

    private boolean pendingRefund(Map<String, Object> batch) {
        Long count = jdbc.queryForObject("select count(*) from refund r join split_snapshot s on s.order_id=r.order_id "
                + "join orders o on o.id=r.order_id left join promotion_refund_posting p on CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) "
                + "where s.promotion_completed_date=? and s.deleted=0 and r.deleted=0 "
                + "and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) "
                + "or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) "
                + "and (r.status='REFUNDING' or (r.status='SUCCESS' and p.refund_no is null))", Long.class, batch.get("stat_date"));
        Long conflict=jdbc.queryForObject("select count(*) from refund_dispatch_history h join orders o on CAST(o.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) join split_snapshot s on s.order_id=o.id where h.review_status='CONFLICT' and s.deleted=0 and s.promotion_completed_date=?",Long.class,batch.get("stat_date"));
        return count != null && count > 0L || conflict!=null && conflict>0L || pendingBalanceReview(batch.get("stat_date"));
    }

    private boolean pendingBalanceReview(Object date) {
        Long review=jdbc.queryForObject("select count(*) from balance_pay_intent i join orders o on o.order_no=i.order_no join split_snapshot s on s.order_id=o.id where i.status='REVIEW' and i.deleted=0 and s.deleted=0 and s.promotion_completed_date=?",Long.class,date);
        return review!=null && review>0L;
    }

    /** 储值和分红共用平台账户行锁，调用方在查询和固化新请求预算的事务内持有锁。 */
    public boolean canReserveStoredValueFee(Object statDate,String payer,long feeFen) {
        if (feeFen<0 || !present(payer)) return false;
        if (statDate==null) return true;
        var batches=jdbc.queryForList("select * from promotion_dividend_batch where stat_date=?",statDate);
        return batches.isEmpty() || sourceBudgetCovers(batches.get(0),payer,feeFen);
    }

    private boolean lockPlatformBudget() {
        var platform=jdbc.queryForList("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1",Long.class);
        return !platform.isEmpty() && !jdbc.queryForList("select subject_id from subject_account where subject_id=? and deleted=0 for update",Long.class,platform.get(0)).isEmpty()
                && (recoveries==null || !recoveries.hasOpenRecovery(platform.get(0)));
    }

    private boolean sourceBudgetCovers(Map<String, Object> batch, String merchant, long additionalFen) {
        if (pendingBalanceReview(batch.get("stat_date"))) return false;
        Long confirmed = jdbc.queryForObject("select coalesce(sum(least(greatest(r.amount,0),greatest(coalesce(r.divided_amount,0),0))),0) from settlement_record r "
                + "join split_snapshot s on s.order_id=r.order_id and s.deleted=0 "
                + "join biz_subject b on b.id=r.subject_id and b.subject_type='PLATFORM' and b.deleted=0 "
                + "where s.promotion_completed_date=? and r.deleted=0 and r.status='SETTLED' "
                + "and r.fund_channel='YEEPAY' and r.divide_status='SUCCESS' and r.divide_merchant_no=? and r.divide_receiver_no=? "
                + "and r.divide_request_id is not null and r.divide_request_id<>'' and r.yeepay_divide_detail_no is not null and r.yeepay_divide_detail_no<>''",
                Long.class, batch.get("stat_date"), merchant, merchant);
        if (confirmed == null) return false;
        // 负向平台分账没有可划出的 YP 正向明细，但实际由原出资资金池承担，仍须冲减同日可支出本金。
        String negativePlatform=" from settlement_record r join split_snapshot s on s.order_id=r.order_id and s.deleted=0 "
                + "join biz_subject b on b.id=r.subject_id and b.subject_type='PLATFORM' and b.deleted=0 "
                + "where s.promotion_completed_date=? and r.deleted=0 and r.status='SETTLED' and r.fund_channel='YEEPAY' and r.amount<0";
        Long unknownNegative=jdbc.queryForObject("select count(*)"+negativePlatform+" and (r.divide_merchant_no is null or r.divide_merchant_no='')",Long.class,batch.get("stat_date"));
        if (unknownNegative!=null && unknownNegative>0) return false;
        Long negative=jdbc.queryForObject("select coalesce(sum(r.amount),0)"+negativePlatform+" and r.divide_merchant_no=?",Long.class,batch.get("stat_date"),merchant);
        confirmed=Math.addExact(confirmed,negative==null?0L:negative);
        Long paid = jdbc.queryForObject("select coalesce(sum(r.amount),0) from settlement_record r join split_snapshot s "
                + "on s.order_id=r.order_id and s.deleted=0 where s.promotion_completed_date=? and r.deleted=0 "
                + "and r.status<>'CANCELED' and exists (select 1 from settlement_record p "
                + "join biz_subject b on b.id=p.subject_id and b.subject_type='PLATFORM' and b.deleted=0 "
                + "where p.order_id=r.order_id and p.deleted=0 and p.status='SETTLED' and p.fund_channel='YEEPAY' "
                + "and p.divide_merchant_no=? and (p.amount<0 or (p.divide_status='SUCCESS' and p.divide_receiver_no=? "
                + "and p.divide_request_id is not null and p.divide_request_id<>'' and p.yeepay_divide_detail_no is not null and p.yeepay_divide_detail_no<>'')))",
                Long.class, batch.get("stat_date"),merchant,merchant);
        if (paid == null) return false;
        long storedFeeUsed=0L;
        if (storedValueFunding != null && merchant.equals(config.platformMerchantNo())) {
            for (long orderId : jdbc.queryForList("select distinct r.order_id from settlement_record r join split_snapshot s "
                    + "on s.order_id=r.order_id and s.deleted=0 where s.promotion_completed_date=? and r.deleted=0 "
                    + "and r.fund_channel='STORED_VALUE'", Long.class, batch.get("stat_date"))) {
                var net=storedValueFunding.confirmedYeepayOrderNet(orderId,merchant);
                if (net!=null) { confirmed=Math.addExact(confirmed,net.platform()); paid=Math.addExact(paid,net.paid()); }
            }
            // 平台留存已经扣减其他储值结算主体的本金，再扣真实发生或已占用的外扣手续费，不能在日分红重复使用。
            String storedFees=" from stored_value_fund_transfer f where f.operation='PAY' and f.merchant_no=? "
                    + "and (f.status in ('READY','PROCESSING','REVIEW','SUCCESS') or (f.status='FAIL' and f.channel_no is not null)) "
                    + "and exists(select 1 from split_snapshot s where s.order_id=f.order_id and s.promotion_completed_date=? and s.deleted=0)";
            Long missing=jdbc.queryForObject("select count(*)"+storedFees+" and fee_amount is null and fee_budget_fen is null",Long.class,merchant,batch.get("stat_date"));
            if (missing!=null && missing>0) return false;
            Long reserved=jdbc.queryForObject("select coalesce(sum(coalesce(fee_amount,fee_budget_fen,0)),0)"+storedFees,Long.class,merchant,batch.get("stat_date"));
            storedFeeUsed=reserved==null ? 0 : reserved;
        }
        // 未核实的历史费用既无实扣证据也无固化上限，不得低估预算；有上限的请求先占该上限。
        Long uncertainFee=jdbc.queryForObject("select count(*) from promotion_dividend_fund_request f join promotion_dividend_detail d on d.id=f.detail_id "
                + "where d.batch_id=? and f.merchant_no=? and f.direction='PAY' and ((f.status in ('READY','PROCESSING','REVIEW','SUCCESS') "
                + "or (f.status='FAIL' and f.channel_no is not null)) and f.fee_fen is null and f.fee_budget_fen is null "
                + "or (f.status='REVIEW' and (f.channel_no is null or f.error_message='渠道成功结果的金额或流水凭证不能核对')))",Long.class,number(batch,"id"),merchant);
        if (uncertainFee!=null && uncertainFee>0L) return false;
        Long unverified=jdbc.queryForObject("select count(*) from promotion_dividend_fund_request f where f.merchant_no=? and f.status='SUCCESS' and "
                + MISSING_SUCCESS_PROOF + " and exists(select 1 from promotion_dividend_detail d where d.id=f.detail_id and d.batch_id=?)",Long.class,merchant,number(batch,"id"));
        if (unverified!=null && unverified>0L) return false;
        Long used = jdbc.queryForObject("select coalesce(sum(case when f.direction='PAY' and f.status in ('SUCCESS','READY','PROCESSING','REVIEW') then coalesce(f.debit_fen,f.amount+coalesce(f.fee_fen,f.fee_budget_fen,0)) "
                + "when f.direction='PAY' and f.status='FAIL' and f.channel_no is not null then coalesce(f.fee_fen,f.fee_budget_fen,0) "
                + "when f.direction='RETURN' and f.status='SUCCESS' then -coalesce(f.credit_fen,0) else 0 end),0) "
                + "from promotion_dividend_fund_request f join promotion_dividend_detail d on d.id=f.detail_id where d.batch_id=? and f.merchant_no=?",
                Long.class, number(batch, "id"),merchant);
        // 平台当日真实可用的归集本金未确认时保持待清算，所有已提交的请求先占额。
        long base = Math.max(0L, confirmed - MallPromotionMath.minimumRetention(paid, (int) number(batch,"platform_min_bps")));
        return used != null && additionalFen<=base-Math.addExact(used,storedFeeUsed);
    }

    private Work insert(long detailId, long amount, Map<String, Object> original, String parent, String merchant, String receiver,long revision) {
        String requestNo = "DV" + UUID.randomUUID().toString().replace("-", "");
        String token=UUID.randomUUID().toString();
        LocalDateTime lease=LocalDateTime.now().plusMinutes(2);
        jdbc.update("insert into promotion_dividend_fund_request(detail_id,direction,origin_id,request_no,parent_merchant_no,merchant_no,receiver_no,amount,status,target_revision,claim_token,lease_until,attempt_count,fee_budget_fen) "
                        + "values(?,?,?,?,?,?,?,?,'PROCESSING',?,?,?,1,?)", detailId, original == null ? "PAY" : "RETURN",
                original == null ? null : number(original, "id"), requestNo, parent, merchant, receiver, amount,revision,token,lease,original==null ? maxFeeFen : null);
        jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",lease,detailId);
        return new Work(new YeepayBalancePort.Request(requestNo, parent, merchant, receiver, amount,
                original == null ? null : string(original, "request_no"), original == null ? null : string(original, "channel_no"),
                original == null ? null : string(original, "detail_no")), false,token);
    }

    private YeepayBalancePort.Request request(Map<String, Object> row, List<Map<String, Object>> history) {
        long originId = number(row, "origin_id");
        Map<String, Object> original = originId == 0 ? null : history.stream().filter(r -> number(r,"id") == originId)
                .findFirst().orElseThrow(() -> new IllegalStateException("日分红原资金请求丢失"));
        return new YeepayBalancePort.Request(string(row, "request_no"), string(row, "parent_merchant_no"), string(row, "merchant_no"),
                string(row, "receiver_no"), number(row, "amount"), original == null ? null : string(original, "request_no"),
                original == null ? null : string(original, "channel_no"), original == null ? null : string(original, "detail_no"));
    }

    public void syncOutstanding() {
        List<Long> ids = jdbc.queryForList("select d.id from promotion_dividend_detail d where d.fund_next_retry_at<=current_timestamp and ("
                + CURRENT_TARGET + "<>0 or exists(select 1 from promotion_dividend_fund_request f where f.detail_id=d.id)) "
                + "order by d.fund_next_retry_at,d.id limit 200", Long.class);
        for (long id : ids) {
            try { syncDetail(id); }
            catch (Exception e) {
                jdbc.update("update promotion_dividend_detail set fund_next_retry_at=? where id=?",LocalDateTime.now().plusMinutes(10),id);
                log.error("日分红渠道资金等待核对 detailId={}", id, e);
            }
        }
    }

    /** 易宝文档允许成功分账后发生冲退，定期重新查证已成功的原划转。 */
    public void recheckConfirmed() {
        LocalDateTime now=LocalDateTime.now(), cutoff = now.minusDays(1), reviewCutoff=now.minusMinutes(15);
        String due="(manual_check_requested=1 or last_check_time<=? or ((status='REVIEW' or fee_fen is null) and last_check_time<=?)) "
                + "and (lease_until is null or lease_until<=?)";
        String recheckable="(status in ('SUCCESS','REVIEW') or (status='FAIL' and channel_no is not null and channel_no<>''))";
        List<Map<String,Object>> rows=jdbc.queryForList("select * from promotion_dividend_fund_request "
                + "where " + recheckable + " and " + due + " order by last_check_time,id limit 100",cutoff,reviewCutoff,now);
        for (Map<String,Object> row:rows) {
            // 即使人工请求与定时复查同时到达，也只能由当前租约写回结果；旧网络响应不能覆盖新证据。
            String token=UUID.randomUUID().toString();
            LocalDateTime claimedAt=LocalDateTime.now();
            int claimed=jdbc.update("update promotion_dividend_fund_request set last_check_time=current_timestamp,manual_check_requested=0,claim_token=?,lease_until=? "
                            + "where id=? and " + recheckable + " and " + due,
                    token,claimedAt.plusMinutes(2),number(row,"id"),cutoff,reviewCutoff,claimedAt);
            if (claimed!=1) continue;
            try { recheck(row,token); }
            catch (Exception e) { log.warn("日分红渠道资金复核待处理 requestNo={}",row.get("request_no")); }
            finally {
                jdbc.update("update promotion_dividend_fund_request set claim_token=null,lease_until=null where id=? and claim_token=?",
                        number(row,"id"),token);
            }
        }
    }

    /** 外扣分账手续费确认为平台费用，补账与状态标志同事务，已成功的真实划转不受补账失败影响。 */
    public void postPendingFees() {
        if (ledger == null) return;
        for (long id : jdbc.queryForList("select id from promotion_dividend_fund_request where direction='PAY' "
                + "and channel_no is not null and status in ('SUCCESS','FAIL','REVIEW') and fee_fen>0 and fee_posted=0 "
                + "and (error_message is null or error_message<>'渠道成功结果的金额或流水凭证不能核对') "
                + "and fee_next_retry_at<=current_timestamp order by fee_next_retry_at,id limit 200", Long.class)) {
            try {
                transactions.executeWithoutResult(s -> postFee(id));
            } catch (Exception e) {
                jdbc.update("update promotion_dividend_fund_request set fee_error_message=?,fee_next_retry_at=? where id=? and fee_posted=0",
                        "平台手续费补账待核查：" + e.getClass().getSimpleName(),LocalDateTime.now().plusMinutes(10),id);
                log.error("日分红平台手续费补账待核对 fundRequestId={}",id,e);
            }
        }
    }

    private void postFee(long id) {
        Map<String,Object> row = jdbc.queryForMap("select * from promotion_dividend_fund_request where id=? for update",id);
        Object posted = row.get("fee_posted");
        if (!List.of("SUCCESS","FAIL","REVIEW").contains(row.get("status")) || !present(string(row,"channel_no")) || !"PAY".equals(row.get("direction")) || number(row,"fee_fen")<=0
                || "渠道成功结果的金额或流水凭证不能核对".equals(row.get("error_message"))
                || Boolean.TRUE.equals(posted) || posted instanceof Number n && n.intValue()!=0) return;
        Long platformId=jdbc.queryForObject("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1", Long.class);
        if (platformId == null) throw new IllegalStateException("平台资金主体缺失");
        ledger.post(new LedgerService.Posting(platformId,"PLATFORM","ADJUST",-number(row,"fee_fen"),LedgerService.BUCKET_AVAILABLE,
                null,null,null,"YEEPAY_FUND_FEE",string(row,"request_no"),LedgerService.SETTLE_SETTLED,"易宝余额分账平台手续费"));
        jdbc.update("update promotion_dividend_fund_request set fee_posted=1,fee_error_message=null,fee_post_time=current_timestamp where id=?",id);
    }

    private void recheck(Map<String,Object> requested,String token) {
        List<Map<String,Object>> history=jdbc.queryForList("select * from promotion_dividend_fund_request where detail_id=? order by id",number(requested,"detail_id"));
        YeepayBalancePort.Result result = channel.query(request(requested,history));
        if (result == null) return;
        transactions.executeWithoutResult(tx -> {
            long detailId=number(requested,"detail_id");
            Long batchId=jdbc.queryForObject("select batch_id from promotion_dividend_detail where id=?",Long.class,detailId);
            var batch=jdbc.queryForMap("select * from promotion_dividend_batch where id=? for update",batchId);
            var detail=jdbc.queryForMap("select * from promotion_dividend_detail where id=? for update",detailId);
            Map<String,Object> row=jdbc.queryForMap("select * from promotion_dividend_fund_request where id=? for update",number(requested,"id"));
            if (!token.equals(string(row,"claim_token")) || !List.of("SUCCESS","REVIEW","FAIL").contains(row.get("status"))) return;
            applyRecheckEvidence(row,batch,detail,result);
        });
    }

    private void applyRecheckEvidence(Map<String,Object> row,Map<String,Object> batch,Map<String,Object> detail,YeepayBalancePort.Result result) {
        if ("FAIL".equals(row.get("status")) && "FAIL".equals(result.status())) {
            FeeEvidence failedFee=confirmedFailureFee(result);
            if (present(result.channelNo()) && !result.channelNo().equals(row.get("channel_no"))
                    || present(result.detailNo()) && !result.detailNo().equals(row.get("detail_no"))
                    || failedFee!=null && differs(row,"fee_fen",failedFee.fee())) {
                jdbc.update("update promotion_dividend_fund_request set status='REVIEW',error_message='失败请求的渠道流水或费用凭证反转',last_check_time=current_timestamp where id=?",number(row,"id"));
            } else if (failedFee!=null) {
                jdbc.update("update promotion_dividend_fund_request set debit_fen=coalesce(debit_fen,?),credit_fen=0,fee_fen=coalesce(fee_fen,?),fee_error_message=null,last_check_time=current_timestamp where id=?",
                        failedFee.debit(),failedFee.fee(),number(row,"id"));
            }
            return;
        }
        FeeEvidence fee="SUCCESS".equals(result.status())?normalizedEvidence(result,number(row,"amount")):null;
        boolean changedEvidence="SUCCESS".equals(result.status()) && (fee==null || !present(result.detailNo()) || !present(result.channelNo())
                || present(string(row,"detail_no")) && !java.util.Objects.equals(string(row,"detail_no"),result.detailNo())
                || present(string(row,"channel_no")) && !java.util.Objects.equals(string(row,"channel_no"),result.channelNo())
                || differs(row,"debit_fen",fee.debit()) || differs(row,"credit_fen",fee.credit()) || differs(row,"fee_fen",fee.fee()));
        if (List.of("FAIL","NOT_FOUND").contains(result.status()) || changedEvidence || "FAIL".equals(row.get("status")) && "SUCCESS".equals(result.status())) {
            // 历史已确认的实际资金，查询 FAIL/NOT_FOUND 并不证明本金已回到原出资商户。
            // 冻结原请求和资金敞口，保留支付、归还和手续费证据，不允许另起 PAY。
            jdbc.update("update promotion_dividend_fund_request set status='REVIEW',error_message=?,last_check_time=current_timestamp,"
                            + "fee_error_message=case when fee_fen>0 then '原资金请求复核异常，已知费用仍保留，退费须实际凭证' else fee_error_message end "
                            + "where id=?",
                    "已确认分账复核异常：" + result.status(), number(row,"id"));
            jdbc.update("update promotion_dividend_detail set fund_next_retry_at=current_timestamp where id=?",number(row,"detail_id"));
            return;
        }
        if (fee!=null) {
            if ("REVIEW".equals(row.get("status"))) {
                if ((row.get("debit_fen")!=null && fee.debit()==null) || (row.get("fee_fen")!=null && fee.fee()==null)
                        || ("RETURN".equals(row.get("direction")) && fee.debit()==null)) return;
                int changed=jdbc.update("update promotion_dividend_fund_request set status='SUCCESS',channel_no=?,detail_no=?,debit_fen=coalesce(debit_fen,?),credit_fen=coalesce(credit_fen,?),fee_fen=coalesce(fee_fen,?),error_message=null,fee_error_message=?,last_check_time=current_timestamp where id=? and status='REVIEW'",
                        result.channelNo(),result.detailNo(),fee.debit(),fee.credit(),fee.fee(),fee.fee()==null?"手续费凭证待核对":null,number(row,"id"));
                if (changed==1 && "RETURN".equals(row.get("direction")) && recoveries!=null) recoveries.recordChannelReturn("PROMOTION_DIVIDEND","DIVIDEND:"+batch.get("stat_date"),number(detail,"subject_id"),string(row,"request_no"),fee.credit());
                jdbc.update("update promotion_dividend_detail set fund_next_retry_at=current_timestamp where id=?",number(detail,"id"));
                return;
            }
            jdbc.update("update promotion_dividend_fund_request set channel_no=coalesce(nullif(channel_no,''),?),detail_no=coalesce(nullif(detail_no,''),?),"
                            + "debit_fen=coalesce(debit_fen,?),credit_fen=coalesce(credit_fen,?),fee_fen=coalesce(fee_fen,?),"
                            + "fee_error_message=case when fee_error_message='手续费凭证待核对' and ? is not null then null else fee_error_message end where id=? and status='SUCCESS'",
                    result.channelNo(),result.detailNo(),fee.debit(),fee.credit(),fee.fee(),fee.fee(),number(row,"id"));
            jdbc.update("update promotion_dividend_detail set fund_next_retry_at=current_timestamp where id=?",number(row,"detail_id"));
        }
    }

    private static long number(Map<String, Object> row, String key) { return PromotionDividendService.number(row, key); }
    private static boolean differs(Map<String,Object> row,String key,Long value) { return row.get(key)!=null && value!=null && number(row,key)!=value; }
    private static String string(Map<String, Object> row, String key) { return row.get(key) instanceof String s ? s : null; }
    private static boolean present(String value) { return value != null && !value.isBlank(); }
    private boolean success(Map<String, Object> row) { return "SUCCESS".equals(row.get("status")); }
    private long signed(Map<String, Object> row) { return ("PAY".equals(row.get("direction")) ? 1 : -1) * number(row, "amount"); }
    private String reason(String text) { return text != null && text.length() > 255 ? text.substring(0, 255) : text; }
    private record Work(YeepayBalancePort.Request request, boolean query,String claimToken) { }
}
