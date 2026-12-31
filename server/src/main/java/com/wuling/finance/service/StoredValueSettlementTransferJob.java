package com.wuling.finance.service;

import com.wuling.finance.port.YeepayBalancePort;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 已实际归集的储值本金按来源账户划转，退款只退回原交易明细。 */
@Component
public class StoredValueSettlementTransferJob {
    private static final Logger log = LoggerFactory.getLogger(StoredValueSettlementTransferJob.class);
    private final JdbcTemplate jdbc;
    private final StoredValueSettlementFundingService funding;
    private final YeepayBalancePort port;
    private final YeepayConfigReader config;
    private final MerchantOnboardService onboard;
    private final LedgerService ledger;
    private final TransactionTemplate transactions;
    private FundRecoveryService recovery;
    private PromotionDividendFundingService dividendFunding;
    private long maxFeeFen=-1;

    public StoredValueSettlementTransferJob(JdbcTemplate jdbc, StoredValueSettlementFundingService funding,
                                           YeepayBalancePort port, YeepayConfigReader config,
                                           MerchantOnboardService onboard, PlatformTransactionManager manager,
                                           LedgerService ledger) {
        this.jdbc = jdbc;
        this.funding = funding;
        this.port = port;
        this.config = config;
        this.onboard = onboard;
        this.ledger = ledger;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Autowired
    void setRecovery(FundRecoveryService recovery) { this.recovery=recovery; }

    @Autowired
    void setDividendFunding(PromotionDividendFundingService dividendFunding) { this.dividendFunding=dividendFunding; }

    @Value("${app.yeepay.balance-divide-max-fee-fen:-1}")
    void setMaxFeeFen(long maxFeeFen) { this.maxFeeFen=maxFeeFen; }

    @Scheduled(cron = "${app.stored-value.transfer-cron:40 */1 * * * ?}")
    public void reconcile() {
        postFees();
        releaseCanceledBeforeSettlement();
        // 持久化待处理订单，优先最近发生结算/冲正的记录；已核对订单按较低频率重新扫描。
        jdbc.update("insert ignore into stored_value_settlement_task(order_id,next_retry_at) select r.order_id,current_timestamp from settlement_record r "
                + "left join stored_value_settlement_task t on t.order_id=r.order_id where r.fund_channel='STORED_VALUE' and r.deleted=0 and t.order_id is null "
                + "group by r.order_id order by max(r.update_time) desc limit 500");
        jdbc.update("update stored_value_settlement_task t set next_retry_at=current_timestamp where next_retry_at>current_timestamp "
                + "and exists(select 1 from settlement_record r where r.order_id=t.order_id and r.fund_channel='STORED_VALUE' and r.deleted=0 and r.update_time>t.last_check_time)");
        for (long orderId : jdbc.queryForList("select order_id from stored_value_settlement_task where next_retry_at<=current_timestamp "
                + "and (lease_until is null or lease_until<=current_timestamp) order by next_retry_at,order_id limit 100",Long.class)) {
            String token=token();
            LocalDateTime now=LocalDateTime.now();
            if(jdbc.update("update stored_value_settlement_task set claim_token=?,lease_until=?,attempt_count=attempt_count+1 "
                    + "where order_id=? and next_retry_at<=? and (lease_until is null or lease_until<=?)",token,now.plusMinutes(5),orderId,now,now)!=1) continue;
            String error=null;
            boolean progressed=false;
            try { progressed=process(orderId); }
            catch(RuntimeException ex){error=ex.getClass().getSimpleName();log.warn("储值订单渠道资金仍需核查 orderId={}",orderId);}
            LocalDateTime retry=LocalDateTime.now().plusMinutes(progressed || error!=null?1:10);
            jdbc.update("update stored_value_settlement_task set last_check_time=?,next_retry_at=?,last_error=?,lease_until=null,claim_token=null where order_id=? and claim_token=?",
                    now,retry,error,orderId,token);
        }
        recheckConfirmed();
    }

    record Operation(long id,long orderId,long subjectId,String token,YeepayBalancePort.Request request,boolean submit) { }
    private record RefundRelease(long id,long epoch) { }

    boolean process(long orderId) {
        Operation operation=transactions.execute(tx -> claim(orderId));
        if(operation==null)return false;
        try {
            YeepayBalancePort.Result result=operation.submit()?port.apply(operation.request()):port.query(operation.request());
            transactions.executeWithoutResult(tx -> finish(operation,result));
        } catch(RuntimeException ex) {
            // 发送结果未获证实，下一次仍按原号查询。
            jdbc.update("update stored_value_fund_transfer set claim_token=null,lease_until=null,next_retry_at=?,error_message=? where id=? and claim_token=? and status='PROCESSING'",
                    LocalDateTime.now().plusMinutes(1),ex.getClass().getSimpleName(),operation.id(),operation.token());
            throw ex;
        }
        postFee(operation.id());
        return true;
    }

    private void finish(Operation op,YeepayBalancePort.Result result) {
        var rows=jdbc.queryForList("select * from stored_value_fund_transfer where id=? and claim_token=? and status='PROCESSING' for update",op.id(),op.token());
        if(rows.isEmpty())return;
        String state=result==null?"PROCESSING":result.status();
        if("SUCCESS".equals(state)) {
            Evidence evidence=evidence(op.request(),result);
            if(evidence==null){
                updateUnknown(op,"REVIEW","渠道成功凭证与原资金请求不一致");
                return;
            }
            jdbc.update("update stored_value_fund_transfer set status='SUCCESS',channel_no=?,detail_no=?,debited_amount=?,credited_amount=?,fee_amount=?,error_message=?,"
                            + "last_check_time=current_timestamp,updated_at=current_timestamp,lease_until=null,claim_token=null where id=? and claim_token=?",
                    result.channelNo(),result.detailNo(),evidence.debit(),evidence.credit(),evidence.fee(),feeError(rows.get(0),evidence.fee()),op.id(),op.token());
            if(op.request().isReturn() && recovery!=null) recovery.recordChannelReturnForOrder(op.orderId(),op.subjectId(),op.request().requestNo(),evidence.credit());
        } else if("FAIL".equals(state)) {
            if(!op.request().isReturn() && result.channelNo()!=null && !result.channelNo().isBlank() && result.feeFen()!=null && result.feeFen()>=0) {
                jdbc.update("update stored_value_fund_transfer set channel_no=?,detail_no=?,fee_amount=? where id=? and claim_token=?",result.channelNo(),result.detailNo(),result.feeFen(),op.id(),op.token());
            }
            updateUnknown(op,"FAIL",shortError(result.error()));
        } else if("UNAVAILABLE".equals(state) && op.submit()) {
            updateUnknown(op,"READY",shortError(result.error()));
        } else if("NOT_FOUND".equals(state) && !op.submit()
                && before(rows.get(0).get("last_submit_time"),LocalDateTime.now().minusMinutes(5))) {
            // 仅明确未找到且已过发送保护期才可按同一请求号重放。
            updateUnknown(op,"READY",shortError(result.error()));
        } else {
            updateUnknown(op,"PROCESSING",result==null?"渠道结果未知":shortError(result.error()));
        }
    }

    private void updateUnknown(Operation op,String state,String error) {
        jdbc.update("update stored_value_fund_transfer set status=?,error_message=?,last_check_time=current_timestamp,updated_at=current_timestamp,"
                + "next_retry_at=?,lease_until=null,claim_token=null where id=? and claim_token=? and status='PROCESSING'",
                state,error,LocalDateTime.now().plusMinutes("FAIL".equals(state)?10:1),op.id(),op.token());
    }

    record Evidence(Long debit,long credit,Long fee) { }

    static Evidence evidence(YeepayBalancePort.Request request,YeepayBalancePort.Result result) {
        if(result.channelNo()==null || result.channelNo().isBlank() || result.detailNo()==null || result.detailNo().isBlank()
                || result.creditFen()==null || result.creditFen()!=request.amountFen())return null;
        Long debit=result.debitFen(),fee=result.feeFen();
        long credit=result.creditFen();
        if(debit!=null && debit<credit || fee!=null && fee<0)return null;
        if(fee==null && debit!=null)fee=debit-credit;
        if(debit==null && fee!=null)debit=Math.addExact(credit,fee);
        if(debit!=null && fee!=null && debit-credit!=fee)return null;
        if(request.isReturn() && debit==null)return null;
        return new Evidence(debit,credit,fee);
    }

    private void postFees() {
        for(long id:jdbc.queryForList("select id from stored_value_fund_transfer where status in ('SUCCESS','FAIL','REVIEW') and channel_no is not null and operation='PAY' and fee_amount>0 and fee_posted=0 and fee_next_retry_at<=current_timestamp order by fee_next_retry_at,id limit 100",Long.class))postFee(id);
    }

    private void postFee(long id) {
        try {
            transactions.executeWithoutResult(tx -> {
                if(lockPlatformBudget()==null)throw new IllegalStateException("缺少平台资金账户");
                var rows=jdbc.queryForList("select * from stored_value_fund_transfer where id=? and status in ('SUCCESS','FAIL','REVIEW') and channel_no is not null and operation='PAY' and fee_amount>0 and fee_posted=0 for update",id);
                if(rows.isEmpty())return;
                var row=rows.get(0);
                Long platformId=jdbc.queryForObject("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1",Long.class);
                if(platformId==null)throw new IllegalStateException("缺少平台手续费资金主体");
                ledger.post(new LedgerService.Posting(platformId,"PLATFORM","ADJUST",-number(row,"fee_amount"),
                        LedgerService.BUCKET_AVAILABLE,number(row,"order_id"),null,number(row,"settlement_id"),
                        "YEEPAY_FUND_FEE",(String)row.get("request_no"),LedgerService.SETTLE_SETTLED,"储值易宝余额分账手续费"));
                jdbc.update("update stored_value_fund_transfer set fee_posted=1 where id=?",id);
            });
        }catch(RuntimeException ex){
            jdbc.update("update stored_value_fund_transfer set fee_next_retry_at=? where id=? and fee_posted=0",LocalDateTime.now().plusMinutes(15),id);
            log.warn("储值渠道手续费待补记 transferId={}",id);
        }
    }

    private Operation claim(long orderId) {
        // 与日分红统一按平台账户行锁串行预占真实余额划转手续费；只在本地事务持有。
        Long platformAvailable=lockPlatformBudget();
        // 与营销端退款对齐锁住原消费来源；目标计算和释放使用同一组退款明细。
        jdbc.queryForList("select id from settlement_record where order_id=? and deleted=0 order by id for update",Long.class,orderId);
        jdbc.queryForList("select u.id from stored_value_funding_use u join stored_value_txn t on t.id=u.pay_txn_id join orders o on t.biz_no=concat('PAY:',o.order_no) "
                + "where o.id=? order by u.id for update",Long.class,orderId);
        List<RefundRelease> refunds=jdbc.query("select r.id,r.source_epoch from stored_value_funding_return r join stored_value_funding_use u on u.id=r.use_id "
                + "join stored_value_txn t on t.id=u.pay_txn_id join orders o on t.biz_no=concat('PAY:',o.order_no) where o.id=? and r.released=0 order by r.id for update",
                (rs,n)->new RefundRelease(rs.getLong(1),rs.getLong(2)),orderId);
        StoredValueSettlementFundingService.OrderFunding current=funding.orderFunding(orderId);
        long revision=current.matched()&&!current.sourceReview()?funding.persistTargets(current):0;
        var pending=jdbc.queryForList("select * from stored_value_fund_transfer where order_id=? and status in ('READY','PROCESSING','REVIEW') order by id limit 1 for update",orderId);
        if(!pending.isEmpty()){
            var row=pending.get(0);
            String status=(String)row.get("status");
            if("REVIEW".equals(status) || leased(row))return null;
            boolean ready="READY".equals(status);
            if(ready){
                boolean returning="RETURN".equals(row.get("operation"));
                if(!current.matched() || current.sourceReview())return null;
                var rec=current.records().stream().filter(r->r.id()==number(row,"settlement_id")).findFirst().orElse(null);
                String payer=(String)row.get("merchant_no");
                if(rec==null)return null;
                long needed=returning?rec.excessForMerchant(payer):rec.merchantTarget(payer)-rec.merchantActual(payer);
                if(needed<number(row,"amount")){
                    // READY 只可能是确认未提交或明确未找到，安全停止这笔旧目标。
                    jdbc.update("update stored_value_fund_transfer set status='CANCELED',updated_at=current_timestamp where id=? and status='READY'",number(row,"id"));
                    return null;
                }
                if(returning?!port.returnAvailable():!port.available())return null;
                if(!returning && (!canPay(rec,payer,(String)row.get("receiver_no"),number(row,"id"))
                        || !feeBudgetAvailable(current,payer,orderId,row,platformAvailable)))return null;
                if(!returning)jdbc.update("update stored_value_fund_transfer set fee_budget_fen=? where id=?",maxFeeFen,number(row,"id"));
            }
            return lease(row,ready);
        }
        if(!current.matched() || current.sourceReview())return null;
        for(var record:current.records()){
            if(record.platform() || record.excessAcrossMerchants()<=0)continue;
            if(!port.returnAvailable() || recentlyFailed(record.id(),"RETURN"))return null;
            var originals=jdbc.queryForList("select t.*,t.amount-coalesce((select sum(r.amount) from stored_value_fund_transfer r where r.original_id=t.id and r.status='SUCCESS'),0) as remaining "
                    + "from stored_value_fund_transfer t where t.settlement_id=? and t.operation='PAY' and t.status='SUCCESS' "
                    + "and (t.error_message is null or t.error_message not like '原成功资金凭证反转%') order by t.id DESC",record.id());
            for(var original:originals){
                String payer=(String)original.get("merchant_no");
                long excess= record.excessForMerchant(payer);
                long amount=Math.min(number(original,"remaining"),excess);
                if(amount>0)return create(record,"RETURN",amount,(String)original.get("parent_merchant_no"),payer,(String)original.get("receiver_no"),number(original,"id"));
            }
            throw new IllegalStateException("找不到可退回的原储值划转明细");
        }
        // 仅释放已经参与本轮目标计算的退款明细；新并发退款继续保持占用。
        // 原已完成的 PAY/RETURN 后续复核异常时，不能以名义目标守恒作为退款复用资金的实账凭证。
        Long disputed=jdbc.queryForObject("select count(*) from stored_value_fund_transfer where order_id=? and (status='REVIEW' or error_message like '原成功资金凭证反转%')",Long.class,orderId);
        if(disputed!=null && disputed>0)return null;
        for(RefundRelease refund:refunds)jdbc.update("update stored_value_funding_return set released=1,release_version=?,release_time=current_timestamp,release_evidence_no=? "
                + "where id=? and source_epoch=? and released=0",revision,"ORDER:"+orderId+":"+revision,refund.id(),refund.epoch());
        if(!port.available())return null;
        String merchant=config.platformMerchantNo();
        if(merchant==null || merchant.isBlank())return null;
        for(var record:current.records()){
            if(record.platform() || record.excessAcrossMerchants()>0 || record.ypActual()>=record.target().yp() || recentlyFailed(record.id(),"PAY"))continue;
            String receiver=onboard.isOnboarded(record.subjectId())?onboard.yeepayMerchantNo(record.subjectId()):null;
            if(!canPay(record,merchant,receiver,0) || !feeBudgetAvailable(current,merchant,orderId,Map.of(),platformAvailable))continue;
            long amount=Math.min(record.target().yp()-record.ypActual(),record.merchantTarget(merchant)-record.merchantActual(merchant));
            if(amount>0)return create(record,"PAY",amount,merchant,merchant,receiver,null);
        }
        return null;
    }

    private boolean canPay(StoredValueSettlementFundingService.RecordFunding record,String payer,String receiver,long exclude) {
        if(payer==null || receiver==null || payer.isBlank() || receiver.isBlank() || record.identityConflict() || record.excessAcrossMerchants()>0
                || maxFeeFen<0 || !payer.equals(config.platformMerchantNo()) || !onboard.isOnboarded(record.subjectId()) || !receiver.equals(onboard.yeepayMerchantNo(record.subjectId())))return false;
        // 未知手续费占用平台付款预算，先核证原资金凭证再继续派发。
        Long unknown=jdbc.queryForObject("select count(*) from stored_value_fund_transfer where merchant_no=? and operation='PAY' and id<>? and ("
                + "(status='SUCCESS' and fee_amount is null) or (status in ('READY','PROCESSING','REVIEW') and fee_amount is null and fee_budget_fen is null) "
                + "or (fee_amount is not null and fee_amount>?))",Long.class,payer,exclude,maxFeeFen);
        return unknown!=null && unknown==0;
    }

    private Long lockPlatformBudget() {
        var subjects=jdbc.queryForList("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1",Long.class);
        if(subjects.isEmpty())return null;
        var accounts=jdbc.queryForList("select available_balance from subject_account where subject_id=? and deleted=0 for update",Long.class,subjects.get(0));
        return accounts.size()==1?accounts.get(0):null;
    }

    private boolean feeBudgetAvailable(StoredValueSettlementFundingService.OrderFunding current,String payer,long orderId,Map<String,Object> old,Long platformAvailable) {
        if(platformAvailable==null || maxFeeFen<0)return false;
        Long debt=jdbc.queryForObject("select count(*) from fund_recovery where receivable_amount>0 and subject_id in "
                + "(select id from biz_subject where subject_type='PLATFORM' and deleted=0)",Long.class);
        if(debt==null || debt>0)return false;
        long exclude=number(old,"id");
        long retained=current.records().stream().filter(StoredValueSettlementFundingService.RecordFunding::platform).mapToLong(r->r.merchantTarget(payer)).sum();
        long used=0;
        var prior=jdbc.queryForList("select fee_amount,fee_budget_fen from stored_value_fund_transfer where order_id=? and merchant_no=? and operation='PAY' and id<>? "
                + "and (status in ('SUCCESS','READY','PROCESSING','REVIEW') or (status='FAIL' and channel_no is not null))",orderId,payer,exclude);
        for(var fee:prior){
            Object value=fee.get("fee_amount")==null?fee.get("fee_budget_fen"):fee.get("fee_amount");
            if(!(value instanceof Number n) || n.longValue()<0)return false;
            used=Math.addExact(used,n.longValue());
        }
        if(maxFeeFen>retained-used)return false;
        var pending=jdbc.queryForList("select coalesce(fee_amount,fee_budget_fen) as reserved from stored_value_fund_transfer where operation='PAY' and fee_posted=0 and id<>? "
                + "and (status in ('SUCCESS','READY','PROCESSING','REVIEW') or (status='FAIL' and channel_no is not null)) "
                + "union all select coalesce(fee_fen,fee_budget_fen) as reserved from promotion_dividend_fund_request where direction='PAY' and fee_posted=0 "
                + "and (status in ('SUCCESS','READY','PROCESSING','REVIEW') or (status='FAIL' and channel_no is not null))",exclude);
        long reserved=0;
        for(var fee:pending){
            if(!(fee.get("reserved") instanceof Number amount) || amount.longValue()<0)return false;
            reserved=Math.addExact(reserved,amount.longValue());
        }
        if(maxFeeFen>platformAvailable-reserved)return false;
        var dates=jdbc.queryForList("select promotion_completed_date from split_snapshot where order_id=? and deleted=0 and promotion_completed_date is not null",orderId);
        if(dates.isEmpty())return true;
        if(dates.size()!=1 || dividendFunding==null)return false;
        long additional=Math.max(0,maxFeeFen-number(old,"fee_budget_fen"));
        return dividendFunding.canReserveStoredValueFee(dates.get(0).get("promotion_completed_date"),payer,additional);
    }

    private void releaseCanceledBeforeSettlement(){
        var rows=jdbc.queryForList("select r.id,r.source_epoch,o.id as order_id from stored_value_funding_return r join stored_value_funding_use u on u.id=r.use_id "
                + "join stored_value_txn t on t.id=u.pay_txn_id join orders o on t.biz_no=concat('PAY:',o.order_no) where r.released=0 and o.status='CANCELED' "
                + "and not exists(select 1 from settlement_record sr where sr.order_id=o.id and sr.fund_channel='STORED_VALUE' and sr.deleted=0) limit 100");
        for(var r:rows)transactions.executeWithoutResult(tx -> {
            long orderId=number(r,"order_id");
            jdbc.queryForList("select id from orders where id=? and status='CANCELED' for update",Long.class,orderId);
            jdbc.update("update stored_value_funding_return set released=1,release_time=current_timestamp,release_evidence_no=? where id=? and source_epoch=? and released=0 "
                    + "and exists(select 1 from orders o where o.id=? and o.status='CANCELED') "
                    + "and not exists(select 1 from settlement_record sr where sr.order_id=? and sr.fund_channel='STORED_VALUE' and sr.deleted=0) "
                    + "and not exists(select 1 from refund_dispatch_history h join orders o on CAST(o.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) where o.id=? and h.review_status='CONFLICT') "
                    + "and not exists(select 1 from balance_pay_intent b join orders o on o.order_no=b.order_no where o.id=? and b.deleted=0 and b.status='REVIEW') "
                    + "and not exists(select 1 from stored_value_fund_transfer tr where tr.order_id=?)",
                    "CANCELED:"+orderId,number(r,"id"),number(r,"source_epoch"),orderId,orderId,orderId,orderId,orderId);
        });
    }

    private boolean recentlyFailed(long settlementId,String operation) {
        Long count=jdbc.queryForObject("select count(*) from stored_value_fund_transfer where settlement_id=? and operation=? and status='FAIL' and next_retry_at>?",
                Long.class,settlementId,operation,LocalDateTime.now());
        return count!=null && count>0;
    }

    private Operation create(StoredValueSettlementFundingService.RecordFunding record,String kind,long amount,String parent,String merchant,String receiver,Long originalId) {
        String requestNo="SVT"+token();
        jdbc.update("insert into stored_value_fund_transfer(settlement_id,order_id,subject_id,request_no,parent_merchant_no,merchant_no,receiver_no,operation,original_id,amount,fee_budget_fen,status) "
                        + "values(?,?,?,?,?,?,?,?,?,?,?,'READY')",record.id(),record.orderId(),record.subjectId(),requestNo,parent,merchant,receiver,kind,originalId,amount,"PAY".equals(kind)?maxFeeFen:null);
        return lease(jdbc.queryForMap("select * from stored_value_fund_transfer where request_no=?",requestNo),true);
    }

    private Operation lease(Map<String,Object> row,boolean submit) {
        String token=token();
        LocalDateTime now=LocalDateTime.now();
        jdbc.update("update stored_value_fund_transfer set status='PROCESSING',claim_token=?,lease_until=?,attempt_count=attempt_count+1,"
                        + "last_submit_time=case when ?=1 then ? else last_submit_time end,updated_at=current_timestamp where id=?",
                token,now.plusMinutes(5),submit?1:0,now,number(row,"id"));
        return operation(row,token,submit);
    }

    private Operation operation(Map<String,Object> row,String token,boolean submit) {
        Map<String,Object> original=row.get("original_id")==null?Map.of():jdbc.queryForMap("select * from stored_value_fund_transfer where id=?",number(row,"original_id"));
        return new Operation(number(row,"id"),number(row,"order_id"),number(row,"subject_id"),token,
                new YeepayBalancePort.Request((String)row.get("request_no"),(String)row.get("parent_merchant_no"),(String)row.get("merchant_no"),
                        (String)row.get("receiver_no"),number(row,"amount"),(String)original.get("request_no"),(String)original.get("channel_no"),(String)original.get("detail_no")),submit);
    }

    private void recheckConfirmed(){
        List<Long> ids=jdbc.queryForList("select t.id from stored_value_fund_transfer t where t.status in ('SUCCESS','REVIEW') and t.next_retry_at<=current_timestamp "
                + "and (t.status='REVIEW' or t.last_check_time is null or t.last_check_time<=? or (t.fee_amount is null and t.last_check_time<=?) "
                + "or t.error_message like '原成功资金凭证反转%') order by t.next_retry_at,t.id limit 50",
                Long.class,LocalDateTime.now().minusHours(12),LocalDateTime.now().minusMinutes(15));
        for(long id:ids){
            Operation op=transactions.execute(tx->{
                var rows=jdbc.queryForList("select * from stored_value_fund_transfer where id=? and status in ('SUCCESS','REVIEW') for update",id);
                if(rows.isEmpty() || leased(rows.get(0)))return null;
                var row=rows.get(0);String token=token();
                jdbc.update("update stored_value_fund_transfer set claim_token=?,lease_until=? where id=?",token,LocalDateTime.now().plusMinutes(5),id);
                return operation(row,token,false);
            });
            if(op==null)continue;
            YeepayBalancePort.Result result=null;
            try{result=port.query(op.request());}catch(RuntimeException ex){log.warn("储值分账复查等待渠道结果 id={}",id);}
            final var checked=result;
            transactions.executeWithoutResult(tx->{
                jdbc.queryForList("select id from settlement_record where order_id=? and deleted=0 order by id for update",Long.class,op.orderId());
                var rows=jdbc.queryForList("select * from stored_value_fund_transfer where id=? and status in ('SUCCESS','REVIEW') and claim_token=? for update",id,op.token());
                if(rows.isEmpty())return;
                var old=rows.get(0);
                Evidence proof=checked!=null && "SUCCESS".equals(checked.status())?evidence(op.request(),checked):null;
                boolean mismatch=checked!=null && ("FAIL".equals(checked.status()) || "NOT_FOUND".equals(checked.status())
                        || ("SUCCESS".equals(checked.status()) && (proof==null || old.get("detail_no")!=null && !Objects.equals(old.get("detail_no"),checked.detailNo())
                        || old.get("channel_no")!=null && !Objects.equals(old.get("channel_no"),checked.channelNo())
                        || conflicts(old.get("debited_amount"),proof.debit()) || conflicts(old.get("credited_amount"),proof.credit()) || conflicts(old.get("fee_amount"),proof.fee()))));
                if(mismatch){
                    // 保留原成功事实；不得仅凭后续查询重放资金。
                    Long active=jdbc.queryForObject("select count(*) from stored_value_fund_transfer where order_id=? and status in ('READY','PROCESSING','REVIEW')",Long.class,op.orderId());
                    if("REVIEW".equals(old.get("status")) || active!=null && active==0)
                        jdbc.update("update stored_value_fund_transfer set status='REVIEW',error_message='原成功资金凭证反转或不一致',last_check_time=current_timestamp,next_retry_at=?,claim_token=null,lease_until=null where id=?",LocalDateTime.now().plusMinutes(15),id);
                    else jdbc.update("update stored_value_fund_transfer set error_message='原成功资金凭证反转待在途请求核查',last_check_time=current_timestamp,next_retry_at=?,claim_token=null,lease_until=null where id=?",LocalDateTime.now().plusMinutes(5),id);
                }else if(proof!=null && (!"REVIEW".equals(old.get("status")) || ((old.get("debited_amount")==null || proof.debit()!=null) && (old.get("fee_amount")==null || proof.fee()!=null)))){
                    jdbc.update("update stored_value_fund_transfer set status='SUCCESS',channel_no=coalesce(channel_no,?),detail_no=coalesce(detail_no,?),debited_amount=coalesce(debited_amount,?),credited_amount=coalesce(credited_amount,?),fee_amount=coalesce(fee_amount,?),"
                                    + "last_check_time=current_timestamp,next_retry_at=?,error_message=?,claim_token=null,lease_until=null where id=?",
                            checked.channelNo(),checked.detailNo(),proof.debit(),proof.credit(),proof.fee(),LocalDateTime.now().plusMinutes(proof.fee()==null?15:720),feeError(old,proof.fee()),id);
                    if(op.request().isReturn() && recovery!=null) recovery.recordChannelReturnForOrder(op.orderId(),op.subjectId(),op.request().requestNo(),proof.credit());
                }else jdbc.update("update stored_value_fund_transfer set last_check_time=current_timestamp,next_retry_at=?,claim_token=null,lease_until=null where id=?",LocalDateTime.now().plusHours(1),id);
            });
            postFee(id);
        }
    }

    private static boolean conflicts(Object old,Long proof){return old instanceof Number n && proof!=null && n.longValue()!=proof;}
    private static String feeError(Map<String,Object> row,Long fee){
        if(fee==null)return "手续费待复核";
        return row.get("fee_budget_fen") instanceof Number budget && fee>budget.longValue()?"实际手续费超过原预占上限":null;
    }
    private static boolean leased(Map<String,Object> row){return row.get("lease_until")!=null && !before(row.get("lease_until"),LocalDateTime.now());}
    private static boolean before(Object t,LocalDateTime limit){
        LocalDateTime time=t instanceof java.sql.Timestamp s?s.toLocalDateTime():t instanceof LocalDateTime l?l:null;
        return time!=null && !time.isAfter(limit);
    }
    private static String token(){return UUID.randomUUID().toString().replace("-","");}
    private static long number(Map<String,Object> row,String key){return StoredValueSettlementFundingService.number(row,key);}
    private static String shortError(String message){return message==null?null:message.substring(0,Math.min(255,message.length()));}
}
