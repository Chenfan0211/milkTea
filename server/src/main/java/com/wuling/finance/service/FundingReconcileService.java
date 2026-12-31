package com.wuling.finance.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 从独立资金请求、追偿和来源凭证发现差异，按稳定业务号去重。 */
@Service
public class FundingReconcileService {
    private record Check(String source, String type, String sql, String expected) { }

    private static final List<Check> CHECKS = List.of(
            new Check("ORDER_SPLIT", "FUND_SPLIT_PENDING", "select t.order_no ref,o.paid_amount amount,coalesce(t.last_error,'原分账事件补偿待核证') detail from fund_split_retry t join orders o on o.id=t.order_id and o.deleted=0 where (t.attempt_count>=3 or t.last_error is not null) and (o.status='COMPLETED' or (o.status in ('CANCELED','REFUNDED') and o.promotion_settlement_paid is not null)) and not exists(select 1 from split_snapshot s where s.order_id=t.order_id and s.deleted=0)", "原分账事件已确认入账"),
            new Check("BALANCE_PAY", "FUND_BALANCE_PAY_REVIEW", "select order_no ref,amount,coalesce(review_reason,'储值扣款意图与资金凭证不一致') detail from balance_pay_intent where deleted=0 and status='REVIEW'", "储值原扣款、补偿和支付状态一致"),
            new Check("RECOVERY", "FUND_RECEIVABLE", "select recovery_no ref, receivable_amount amount, status detail from fund_recovery where receivable_amount>0", "应收已实际收回"),
            new Check("RECOVERY", "FUND_RETURN_REVIEW", "select recovery_no ref, channel_review_amount amount, '原渠道归还凭证待复核' detail from fund_recovery where channel_review_amount>0", "原归还流水再次确认"),
            new Check("DIVIDEND", "FUND_REQUEST_UNKNOWN", "select f.request_no ref, f.amount, f.status detail from promotion_dividend_fund_request f where f.status='REVIEW' or (f.create_time<timestampadd(hour,-1,current_timestamp) and (f.status in ('READY','PROCESSING') or (f.status='FAIL' and not exists(select 1 from promotion_dividend_fund_request n where n.detail_id=f.detail_id and n.direction=f.direction and n.id>f.id))))", "渠道最终凭证"),
            new Check("DIVIDEND", "FUND_FEE_MISMATCH", "select request_no ref, coalesce(fee_fen,0) amount, '费用待核证或记账' detail from promotion_dividend_fund_request where channel_no is not null and direction='PAY' and (fee_fen is null or (fee_fen>0 and fee_posted=0))", "实际费用已确认记账"),
            new Check("DIVIDEND", "FUND_FEE_BUDGET_EXCEEDED", "select request_no ref,fee_fen-fee_budget_fen amount,'实际手续费超原核证上限' detail from promotion_dividend_fund_request where direction='PAY' and fee_budget_fen is not null and fee_fen>fee_budget_fen", "实际超支已记账并核证"),
            new Check("DIVIDEND", "FUND_PENDING_CREDIT", "select cast(id as char) ref, pending_credit_fen amount, '待补记本地收益' detail from promotion_dividend_detail where pending_credit_fen>0", "本地收益已入账"),
            new Check("STORED_TRANSFER", "FUND_REQUEST_UNKNOWN", "select f.request_no ref, f.amount, f.status detail from stored_value_fund_transfer f where f.status='REVIEW' or (f.created_at<timestampadd(hour,-1,current_timestamp) and (f.status in ('READY','PROCESSING') or (f.status='FAIL' and not exists(select 1 from stored_value_fund_transfer n where n.settlement_id=f.settlement_id and n.operation=f.operation and n.id>f.id))))", "渠道最终凭证"),
            new Check("STORED_TRANSFER", "FUND_FEE_MISMATCH", "select request_no ref, coalesce(fee_amount,0) amount, '划转费用待核证或记账' detail from stored_value_fund_transfer where operation='PAY' and channel_no is not null and (fee_amount is null or (fee_amount>0 and fee_posted=0))", "划转费用已确认记账"),
            new Check("STORED_TRANSFER", "FUND_FEE_BUDGET_EXCEEDED", "select request_no ref,fee_amount-fee_budget_fen amount,'实际手续费超原核证上限' detail from stored_value_fund_transfer where operation='PAY' and fee_budget_fen is not null and fee_amount>fee_budget_fen", "实际超支已记账并核证"),
            new Check("RECHARGE", "FUND_REQUEST_UNKNOWN", "select f.request_no ref, f.amount, f.status detail from stored_value_recharge_collect_request f where f.status='REVIEW' or (f.created_at<timestampadd(hour,-1,current_timestamp) and (f.status in ('READY','PROCESSING') or (f.status='FAIL' and not exists(select 1 from stored_value_recharge_collect_request n where n.source_no=f.source_no and n.id>f.id))))", "实际归集最终凭证"),
            new Check("RECHARGE", "FUND_FEE_MISMATCH", "select source_no ref, coalesce(receipt_fee_amount,0) amount, '归集费用待核证或记账' detail from stored_value_recharge_collect where status='SUCCESS' and (receipt_fee_amount is null or (receipt_fee_amount>0 and fee_posted=0))", "实际归集费用已记账"),
            new Check("RECHARGE_SOURCE", "FUND_SOURCE_MISMATCH", "select l.source_no ref, l.amount, '充值本金原支付凭证不一致' detail from stored_value_funding_lot l where l.source_channel in ('YEEPAY','WXPAY') and not exists(select 1 from payment p where CAST(p.order_no AS BINARY(512))=CAST(l.source_no AS BINARY(512)) and p.deleted=0 and p.biz_type='STORED_VALUE' and p.standard_status='PAID' and CAST(UPPER(p.channel) AS BINARY(64))=CAST(UPPER(l.source_channel) AS BINARY(64)) and CAST(p.transaction_id AS BINARY(512))=CAST(l.transaction_id AS BINARY(512)) and CAST(p.fund_merchant_no AS BINARY(256))=CAST(l.merchant_no AS BINARY(256)) and p.amount=l.amount)", "原充值款状态及商编金额一致"),
            new Check("STORED_SOURCE", "STORED_VALUE_UNFUNDED", "select concat(settlement_id,':',source_key) ref, target_amount amount, source_channel detail from stored_value_settlement_fund where status='CURRENT' and target_amount>0 and source_channel in ('UNKNOWN','GAP')", "原资金来源或有效补贴"),
            new Check("DIRECT_SOURCE", "FUND_SOURCE_MISMATCH", "select cast(r.id as char) ref, r.amount, '原付款商编或分账凭证不完整' detail from settlement_record r where r.deleted=0 and r.status='SETTLED' and r.fund_channel in ('YEEPAY','WXPAY') and r.amount>0 and (not exists(select 1 from payment p where p.order_no=r.order_no and p.deleted=0 and p.channel=r.fund_channel and p.standard_status in ('PAID','REFUNDING','REFUNDED') and p.fund_merchant_no is not null and p.fund_merchant_no<>'' and p.transaction_id is not null and p.transaction_id<>'') or (r.fund_channel='YEEPAY' and r.divide_status='SUCCESS' and (r.divide_merchant_no is null or r.divide_receiver_no is null or r.yeepay_divide_detail_no is null or not exists(select 1 from payment p where p.order_no=r.order_no and p.channel='YEEPAY' and p.fund_merchant_no=r.divide_merchant_no and p.deleted=0))))", "支付及分账原商编和真实流水一致"),
            new Check("DIRECT_DIVIDE", "FUND_SOURCE_MISMATCH", "select cast(id as char) ref,abs(amount) amount,'原易宝分账请求历史凭证待核证' detail from settlement_record where deleted=0 and fund_channel='YEEPAY' and divide_status='REVIEW'", "原分账流水和实收商编再次核证"),
            new Check("ORDER_SOURCE", "FUND_SOURCE_MISMATCH", "select cast(r.id as char) ref,r.amount,'原支付渠道未确认或存在重复已支付单' detail from settlement_record r where r.deleted=0 and r.status='SETTLED' and r.amount>0 and (r.fund_channel is null or r.fund_channel='UNKNOWN' or (select count(*) from payment p where p.order_no=r.order_no and p.deleted=0 and p.standard_status in ('PAID','REFUNDING','REFUNDED') and (p.biz_type='ORDER' or p.biz_type is null))>1)", "唯一真实原支付来源"),
            new Check("PAYOUT", "FUND_REQUEST_UNKNOWN", "select request_no ref, amount, state detail from withdrawal_dispatch_task where state='REVIEW' or (state in ('READY','PROCESSING') and create_time<timestampadd(hour,-1,current_timestamp))", "出款最终凭证"),
            new Check("PAYOUT", "PAYOUT_MISMATCH", "select withdraw_no ref, amount, '提现到账或手续费凭证不完整' detail from withdrawal where deleted=0 and status='PAID' and payout_channel in ('YEEPAY','WXPAY') and (actual_received_amount is null or fee is null or actual_received_amount<0 or fee<0 or actual_received_amount+fee<>amount or provider_settlement_no is null or provider_settlement_no='')", "真实结算毛额等于净额加手续费"),
            new Check("PAYOUT_REVIEW", "PAYOUT_MISMATCH", "select request_no ref,amount,last_error detail from withdrawal_dispatch_task where state in ('SUCCESS','FAIL') and last_error like '终态复查%'", "已到账或失败凭证再次核证"),
            new Check("PAYOUT_CONFLICT", "PAYOUT_MISMATCH", "select cast(id as char) ref,gross_amount amount,'提现终态与后续渠道凭证冲突' detail from withdrawal_payout_conflict where status='OPEN'", "渠道最终状态和实际账务已核证"),
            new Check("PROMOTION_PURCHASE", "FUND_PURCHASE_UNVERIFIED", "select order_no ref,amount,review_reason detail from promotion_purchase_finance where review_reason is not null and review_reason<>''", "等级开通费真实支付或退款凭证已核证"),
            new Check("REFUND_CHANNEL", "FUND_REFUND_CHANNEL_UNKNOWN", "select r.refund_no ref,r.amount,coalesce(r.dispatch_error,r.dispatch_state) detail from refund r where r.deleted=0 and ((r.status='REFUNDING' and r.apply_time<timestampadd(hour,-1,current_timestamp)) or (r.status='FAILED' and r.dispatch_state<>'VERIFIED_FAILED')) and exists(select 1 from payment p where p.order_no=r.order_no and p.deleted=0 and p.channel in ('YEEPAY','WXPAY','STORED_VALUE') and (p.biz_type='ORDER' or p.biz_type is null) and p.standard_status in ('PAID','REFUNDING','REFUNDED'))", "原退款号的最终金额和状态已核证"),
            new Check("REFUND_HISTORY", "FUND_REFUND_CHANNEL_UNKNOWN", "select refund_no ref,amount,'历史明确失败原号后续确认成功' detail from refund_dispatch_history where review_status='CONFLICT'", "原订单及全部退款流水已独立核证"),
            new Check("LEGACY_REFUND", "FUND_REFUND_LEGACY_REVIEW", "select r.refund_no ref,r.amount,'历史退款缺少逐单冲正目标及流水' detail from refund r join split_snapshot s on s.order_id=r.order_id and s.deleted=0 join funding_hardening_cutover c on c.id=1 where r.deleted=0 and r.status='SUCCESS' and s.promotion_rule_version is null and r.complete_time>=s.create_time and r.complete_time<case when exists(select 1 from settlement_record x where x.order_id=r.order_id and x.fund_channel='STORED_VALUE' and x.deleted=0) then c.effective_time else c.order_refund_effective_time end and not exists(select 1 from fund_order_refund_target t where CAST(t.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256))) and not exists(select 1 from fund_flow f where f.order_id=r.order_id and f.biz_type='REFUND' and f.biz_no=r.refund_no and f.deleted=0) and exists(select 1 from settlement_record x where x.order_id=r.order_id and x.deleted=0 and x.status<>'CANCELED' and x.amount<>0)", "历史退款实际冲正凭证已核证"),
            new Check("REFUND", "FUND_REFUND_PENDING", "select r.refund_no ref,r.amount,'退款成功未冲正或补偿事件缺失' detail from refund r join orders o on o.id=r.order_id join split_snapshot s on s.order_id=o.id and s.deleted=0 join funding_hardening_cutover c on c.id=1 left join fund_refund_retry t on CAST(t.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) where r.deleted=0 and r.status='SUCCESS' and (r.complete_time<timestampadd(hour,-1,current_timestamp) or t.attempt_count>=3) and ((s.promotion_rule_version is not null and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) and not exists(select 1 from promotion_refund_posting p where CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) or (s.promotion_rule_version is null and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) or (o.funding_settlement_paid is null and r.complete_time>=s.create_time)) and r.complete_time>=case when exists(select 1 from settlement_record sr where sr.order_id=o.id and sr.fund_channel='STORED_VALUE' and sr.deleted=0) then c.effective_time else c.order_refund_effective_time end and not exists(select 1 from fund_order_refund_target p where CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))))", "退款冲正已完成")
    );

    private final JdbcTemplate jdbc;
    private final FundRecoveryService recoveries;

    public FundingReconcileService(JdbcTemplate jdbc, FundRecoveryService recoveries) {
        this.jdbc = jdbc;
        this.recoveries = recoveries;
    }

    public int scan() {
        recoverChannelEvidence();
        refreshChannelReturnReview();
        int found = 0;
        for (Check check : CHECKS) {
            for (var row : jdbc.queryForList(check.sql())) {
                String ref = String.valueOf(row.get("ref"));
                String key = key(check,ref);
                int changed = jdbc.update("insert ignore into reconcile_issue(funding_key,issue_type,order_no,system_value,third_value,diff_amount,found_time,status,deleted) "
                                + "values(?,?,?,?,?,?,current_timestamp,'OPEN',0)",
                        key,check.type(),clip(ref,64),clip(String.valueOf(row.get("detail")),64),check.expected(),number(row,"amount"));
                if (changed == 1) {
                    found++;
                } else {
                    var previous=jdbc.queryForMap("select status,deleted from reconcile_issue where funding_key=?",key);
                    boolean open="OPEN".equals(previous.get("status")) && number(previous,"deleted")==0;
                    if (open || outstanding(key)) {
                        jdbc.update("update reconcile_issue set system_value=?,diff_amount=?,status='OPEN',deleted=0 where funding_key=?",
                                clip(String.valueOf(row.get("detail")),64),number(row,"amount"),key);
                        if (!open) found++;
                    }
                }
            }
        }
        return found;
    }

    public boolean outstanding(String fundingKey) {
        for (Check check : CHECKS) {
            String prefix=check.type()+":"+check.source()+":";
            if (fundingKey.startsWith(prefix)) {
                if ("FUND_FEE_BUDGET_EXCEEDED".equals(check.type())) {
                    String table="DIVIDEND".equals(check.source())?"promotion_dividend_fund_request":"stored_value_fund_transfer";
                    // 历史超支保存原预算，上限不可事后覆盖。实际费用已核证记账时可凭财务证据销账。
                    return jdbc.queryForList("select id from "+table+" where request_no=? and status in ('SUCCESS','FAIL') and fee_posted=1",fundingKey.substring(prefix.length())).isEmpty();
                }
                // Exact source identity, independent of the displayed (possibly shortened) reference.
                return jdbc.queryForList("select x.ref from ("+check.sql()+") x where x.ref=?",fundingKey.substring(prefix.length())).size()>0;
            }
        }
        return true;
    }

    /** 唤醒已提交原请求的渠道查证任务，保留既有业务号、请求状态与领取租约。 */
    public boolean requestRecheck(String fundingKey) {
        if (fundingKey==null) return false;
        String[] key=fundingKey.split(":",3);
        if (key.length!=3) return false;
        String ref=key[2];
        return switch (key[1]) {
            case "DIVIDEND" -> {
                int checked=jdbc.update("update promotion_dividend_fund_request set manual_check_requested=1 where request_no=? and (status in ('SUCCESS','REVIEW') or (status='FAIL' and channel_no is not null and channel_no<>''))",ref);
                int due=jdbc.update("update promotion_dividend_detail d set d.fund_next_retry_at=current_timestamp where exists(select 1 from promotion_dividend_fund_request f where f.detail_id=d.id and f.request_no=? and f.status='PROCESSING')",ref);
                yield checked+due>0;
            }
            case "STORED_TRANSFER" -> {
                int due=jdbc.update("update stored_value_fund_transfer set next_retry_at=current_timestamp where request_no=? and status in ('SUCCESS','PROCESSING','REVIEW')",ref);
                jdbc.update("update stored_value_settlement_task t set t.next_retry_at=current_timestamp where exists(select 1 from stored_value_fund_transfer f where f.order_id=t.order_id and f.request_no=? and f.status='PROCESSING')",ref);
                yield due>0;
            }
            case "RECHARGE" -> {
                int due=jdbc.update("update stored_value_recharge_collect_request set next_retry_at=current_timestamp where (request_no=? or source_no=?) and status in ('SUCCESS','PROCESSING','REVIEW')",ref,ref);
                jdbc.update("update stored_value_recharge_collect set next_retry_at=current_timestamp where (request_no=? or source_no=?) and status in ('SUCCESS','PROCESSING','REVIEW')",ref,ref);
                yield due>0;
            }
            case "PAYOUT" -> jdbc.update("update withdrawal_dispatch_task set next_retry_at=current_timestamp where request_no=? and state in ('PROCESSING','REVIEW')",ref)>0;
            case "PAYOUT_REVIEW" -> jdbc.update("update withdrawal_dispatch_task set next_retry_at=current_timestamp where request_no=? and state in ('SUCCESS','FAIL') and last_error like '终态复查%'",ref)>0;
            default -> false;
        };
    }

    /** 回调先于本地追偿建档时，也能以已确认的原请求补齐渠道凭证。 */
    private void recoverChannelEvidence() {
        for (var r : jdbc.queryForList("select f.request_no,f.credit_fen,d.subject_id,b.stat_date from promotion_dividend_fund_request f "
                + "join promotion_dividend_detail d on d.id=f.detail_id join promotion_dividend_batch b on b.id=d.batch_id "
                + "where f.direction='RETURN' and f.status='SUCCESS' and f.credit_fen>0 and f.create_time>=(select effective_time from funding_hardening_cutover where id=1) "
                + "and exists(select 1 from fund_recovery r where r.biz_type='PROMOTION_DIVIDEND' and r.biz_no=concat('DIVIDEND:',b.stat_date) and r.subject_id=d.subject_id and r.channel_returned_amount<r.target_amount) "
                + "and f.credit_fen>(select coalesce(sum(e.amount),0) from fund_recovery_event e where e.event_type='CHANNEL_RETURN' and e.proof_no=f.request_no) order by f.id limit 100")) {
            recoveries.recordChannelReturn("PROMOTION_DIVIDEND","DIVIDEND:"+r.get("stat_date"),number(r,"subject_id"),String.valueOf(r.get("request_no")),number(r,"credit_fen"));
        }
        for (var r : jdbc.queryForList("select f.request_no,f.credited_amount,f.order_id,f.subject_id from stored_value_fund_transfer f "
                + "where f.operation='RETURN' and f.status='SUCCESS' and f.credited_amount>0 and f.created_at>=(select effective_time from funding_hardening_cutover where id=1) "
                + "and exists(select 1 from fund_recovery r where r.order_id=f.order_id and r.subject_id=f.subject_id and r.settlement_id=f.settlement_id and r.channel_returned_amount<r.target_amount) "
                + "and f.credited_amount>(select coalesce(sum(e.amount),0) from fund_recovery_event e where e.event_type='CHANNEL_RETURN' and e.proof_no=f.request_no) order by f.id limit 100")) {
            recoveries.recordChannelReturnForOrder(number(r,"order_id"),number(r,"subject_id"),String.valueOf(r.get("request_no")),number(r,"credited_amount"));
        }
    }

    /** 历史归还凭证不删除，渠道反转或待复核金额单独占用并进入对账池。 */
    void refreshChannelReturnReview() {
        jdbc.update("update fund_recovery r set channel_review_amount=(select coalesce(sum(e.amount),0) from fund_recovery_event e "
                + "where e.recovery_no=r.recovery_no and e.event_type='CHANNEL_RETURN' and ((r.biz_type='PROMOTION_DIVIDEND' and not exists(select 1 from promotion_dividend_fund_request f where f.request_no=e.proof_no and f.direction='RETURN' and f.status='SUCCESS' and f.credit_fen>=(select coalesce(sum(a.amount),0) from fund_recovery_event a where a.event_type='CHANNEL_RETURN' and a.proof_no=e.proof_no))) "
                + "or (r.biz_type='ORDER_REFUND' and not exists(select 1 from stored_value_fund_transfer f where f.request_no=e.proof_no and f.operation='RETURN' and f.status='SUCCESS' and f.credited_amount>=(select coalesce(sum(a.amount),0) from fund_recovery_event a where a.event_type='CHANNEL_RETURN' and a.proof_no=e.proof_no))))) "
                + "where r.channel_returned_amount>0 or r.channel_review_amount>0");
    }

    private static String key(Check check,String ref) { return check.type()+":"+check.source()+":"+ref; }
    private static String clip(String value,int length) { return value.length()<=length?value:value.substring(0,length); }
    private static long number(Map<String,Object> row,String field) { return row.get(field) instanceof Number n?n.longValue():0L; }
}
