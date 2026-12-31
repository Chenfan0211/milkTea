package com.wuling.finance.service;

import com.wuling.common.api.ResultCode;
import com.wuling.common.api.PageResult;
import com.wuling.common.exception.BusinessException;
import com.wuling.finance.yeepay.YeepayConfigReader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 财务独立核证资金补贴，只有不同操作人确认的实际到账凭证进入资金来源。 */
@Service
public class FundingSubsidyService {
    private final JdbcTemplate jdbc;
    private final YeepayConfigReader config;
    private final StoredValueSettlementFundingService funding;

    public FundingSubsidyService(JdbcTemplate jdbc,YeepayConfigReader config,StoredValueSettlementFundingService funding) {
        this.jdbc=jdbc;
        this.config=config;
        this.funding=funding;
    }

    public PageResult<Map<String,Object>> list(long current,long size) {
        long page=Math.max(1,current), limit=Math.min(200,Math.max(1,size));
        long count=Objects.requireNonNullElse(jdbc.queryForObject("select count(*) from funding_subsidy",Long.class),0L);
        long offset=page>count/limit+1?count:Math.multiplyExact(page-1,limit);
        return PageResult.of(jdbc.queryForList("select * from funding_subsidy order by id desc limit ? offset ?",limit,offset),page,limit,count);
    }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public Map<String,Object> propose(String subsidyNo,String orderNo,long subjectId,String channel,String merchant,long amount,long operatorId) {
        if (subsidyNo==null || subsidyNo.isBlank() || subsidyNo.length()>128 || orderNo==null || orderNo.isBlank() || amount<=0 || operatorId<=0) throw invalid("补贴单号、订单、金额和操作人必须有效");
        verifyMerchant(channel,merchant);
        long orderId=lockSettlement(orderNo,subjectId);
        var existing=jdbc.queryForList("select * from funding_subsidy where subsidy_no=? for update",subsidyNo);
        if (!existing.isEmpty()) {
            var row=existing.get(0);
            if (!orderNo.equals(row.get("biz_no")) || subjectId!=number(row,"subject_id") || !channel.equals(row.get("channel"))
                    || !merchant.equals(row.get("payer_merchant_no")) || amount!=number(row,"amount") || operatorId!=number(row,"proposed_by")) throw invalid("补贴单号已用于不同业务");
            return row;
        }
        Long pending=jdbc.queryForObject("select coalesce(sum(amount),0) from funding_subsidy where biz_no=? and subject_id=? and status='PENDING'",Long.class,orderNo,subjectId);
        if (amount>gap(orderId,subjectId)-Objects.requireNonNullElse(pending,0L)) throw invalid("补贴超过待证明的资金缺口");
        jdbc.update("insert into funding_subsidy(subsidy_no,biz_no,subject_id,channel,payer_merchant_no,amount,proposed_by,status) values(?,?,?,?,?,?,?,'PENDING')",
                subsidyNo,orderNo,subjectId,channel,merchant,amount,operatorId);
        return row(subsidyNo);
    }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public Map<String,Object> confirm(String subsidyNo,long received,String proofNo,long operatorId) {
        if (received<=0 || proofNo==null || proofNo.isBlank() || proofNo.length()>128 || operatorId<=0) throw invalid("实际补贴金额和渠道凭证必须有效");
        proofNo=proofNo.strip();
        var initial=row(subsidyNo);
        if ("CONFIRMED".equals(initial.get("status")) && received==number(initial,"confirmed_amount") && proofNo.equals(initial.get("proof_no")) && operatorId==number(initial,"approved_by")) return initial;
        String orderNo=String.valueOf(initial.get("biz_no"));
        long subject=number(initial,"subject_id");
        long orderId=lockSettlement(orderNo,subject);
        var saved=jdbc.queryForMap("select * from funding_subsidy where subsidy_no=? for update",subsidyNo);
        if ("CONFIRMED".equals(saved.get("status")) && received==number(saved,"confirmed_amount") && proofNo.equals(saved.get("proof_no")) && operatorId==number(saved,"approved_by")) return saved;
        if (!"PENDING".equals(saved.get("status")) || operatorId==number(saved,"proposed_by") || received>number(saved,"amount") || received>gap(orderId,subject)) throw invalid("须由另一财务人员核证，且实际补贴金额不得超过申请及当前缺口");
        String channel=String.valueOf(saved.get("channel"));
        verifyMerchant(channel,String.valueOf(saved.get("payer_merchant_no")));
        assertIndependentProof(channel,proofNo);
        jdbc.update("update funding_subsidy set confirmed_amount=?,proof_no=?,approved_by=?,status='CONFIRMED' where id=?",received,proofNo,operatorId,number(saved,"id"));
        return row(subsidyNo);
    }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public Map<String,Object> cancel(String subsidyNo,String reason,long operatorId) {
        if (reason==null || reason.isBlank() || reason.length()>255 || operatorId<=0) throw invalid("撤销待复核补贴须登记原因和操作人");
        var saved=jdbc.queryForMap("select * from funding_subsidy where subsidy_no=? for update",subsidyNo);
        if ("CANCELED".equals(saved.get("status"))) return saved;
        if (!"PENDING".equals(saved.get("status"))) throw invalid("已核证到账的补贴须保留资金凭证");
        jdbc.update("update funding_subsidy set status='CANCELED',cancelled_by=?,cancel_reason=?,cancel_time=current_timestamp where id=?",operatorId,reason.strip(),number(saved,"id"));
        return row(subsidyNo);
    }

    private long lockSettlement(String orderNo,long subjectId) {
        var rows=jdbc.queryForList("select order_id from settlement_record where order_no=? and subject_id=? and fund_channel='STORED_VALUE' and status='SETTLED' and deleted=0 order by id for update",orderNo,subjectId);
        if (rows.isEmpty()) throw invalid("原储值结算不存在");
        return number(rows.get(0),"order_id");
    }

    private long gap(long orderId,long subjectId) {
        var current=funding.orderFunding(orderId);
        if (!current.matched() || current.sourceReview()) return 0;
        return current.records().stream().filter(r->r.subjectId()==subjectId).flatMap(r->r.parts().stream())
                .filter(p->"GAP".equals(p.pool().channel())).mapToLong(StoredValueSettlementFundingService.Part::amount).reduce(0L,Math::addExact);
    }

    private Map<String,Object> row(String subsidyNo) {
        var rows=jdbc.queryForList("select * from funding_subsidy where subsidy_no=?",subsidyNo);
        if (rows.isEmpty()) throw new BusinessException(ResultCode.NOT_FOUND,"补贴凭证不存在");
        return rows.get(0);
    }

    private void verifyMerchant(String channel,String merchant) {
        String expected="YEEPAY".equals(channel)?config.platformMerchantNo():"WXPAY".equals(channel)?config.wxMerchantNo():null;
        if (expected==null || expected.isBlank() || !expected.equals(merchant)) throw invalid("补贴渠道与已配置实际出资商户不匹配");
    }

    private void assertIndependentProof(String channel,String proofNo) {
        Long known=jdbc.queryForObject("select count(*) from payment where channel=? and transaction_id=? and deleted=0",Long.class,channel,proofNo);
        Long payout=jdbc.queryForObject("select count(*) from withdrawal where payout_channel=? and provider_settlement_no=? and deleted=0",Long.class,channel,proofNo);
        if (Objects.requireNonNullElse(known,0L)>0 || Objects.requireNonNullElse(payout,0L)>0) throw invalid("补贴凭证已属于原支付或提现流水");
        if ("YEEPAY".equals(channel)) {
            Long transferred=jdbc.queryForObject("select (select count(*) from stored_value_fund_transfer where channel_no=? or detail_no=?) "
                    + "+(select count(*) from promotion_dividend_fund_request where channel_no=? or detail_no=?) "
                    + "+(select count(*) from stored_value_recharge_collect where channel_no=? or detail_no=?)",
                    Long.class,proofNo,proofNo,proofNo,proofNo,proofNo,proofNo);
            if (Objects.requireNonNullElse(transferred,0L)>0) throw invalid("补贴凭证已属于易宝归集、分红或划转流水");
        }
    }

    private static long number(Map<String,Object> row,String key) { return row.get(key) instanceof Number n?n.longValue():0L; }
    private static BusinessException invalid(String text) { return new BusinessException(ResultCode.BAD_REQUEST,text); }
}
