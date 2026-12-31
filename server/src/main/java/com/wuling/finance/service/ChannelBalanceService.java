package com.wuling.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SubjectAccountMapper;
import com.wuling.finance.mapper.WithdrawalMapper;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 渠道可提现额计算（只读，不落表）。
 *
 * <p><b>为什么需要它</b>：余额池不分渠道（{@code subject_account} 只有
 * available / frozen / deposit 三个桶），但资金实际分散在两个资金池：
 * 微信收的钱在微信商户号，易宝收的钱在经营者子商户待结算账户。
 *
 * <p>若不做渠道校验，一个主体「易宝只剩 500 元」时提 1500 元，
 * 易宝侧结算必然失败（余额不足），钱只能从微信池垫付——这是真正的资损。
 *
 * <p><b>算法</b>：<pre>
 *   易宝可提现额 = Σ 该主体在易宝渠道已分账成功的结算记录
 *                - 已退款/已冲正部分
 *                - 已发起但未完成的易宝提现
 * </pre>
 * 只统计 {@code divide_status = SUCCESS} 的记录，因为只有真正分到子商户的钱
 * 才能从子商户结算出来。{@code PENDING_ONBOARD}（未入驻尚未分账）的钱
 * 还在平台待分账账户，不能计入可提现额。
 */
@Service
public class ChannelBalanceService {

    private static final Logger log = LoggerFactory.getLogger(ChannelBalanceService.class);

    private final SettlementRecordMapper settlementRecordMapper;
    private final WithdrawalMapper withdrawalMapper;
    private final SubjectAccountMapper subjectAccountMapper;
    private JdbcTemplate promotionJdbc;
    private PromotionDividendFundingService dividendFunding;
    private StoredValueSettlementFundingService storedValueFunding;
    private FundRecoveryService fundRecovery;
    private YeepayConfigReader merchantConfig;
    private MerchantOnboardService onboard;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    void setPromotionJdbc(JdbcTemplate jdbc) { this.promotionJdbc = jdbc; }

    @Autowired
    void setDividendFunding(PromotionDividendFundingService funding) { this.dividendFunding = funding; }

    @Autowired
    void setStoredValueFunding(StoredValueSettlementFundingService funding) { this.storedValueFunding = funding; }

    @Autowired
    void setFundRecovery(FundRecoveryService service) { this.fundRecovery = service; }

    @Autowired
    void setMerchantIdentity(YeepayConfigReader config, MerchantOnboardService onboard) {
        this.merchantConfig = config;
        this.onboard = onboard;
    }

    public ChannelBalanceService(SettlementRecordMapper settlementRecordMapper,
                                 WithdrawalMapper withdrawalMapper,
                                 SubjectAccountMapper subjectAccountMapper) {
        this.settlementRecordMapper = settlementRecordMapper;
        this.withdrawalMapper = withdrawalMapper;
        this.subjectAccountMapper = subjectAccountMapper;
    }

    /** 提现事务中先锁账户，再校验具体渠道可提，避免并发申请跨池超额。 */
    public void lockPromotionAccount(Long subjectId) {
        if (subjectId == null || subjectAccountMapper.selectBySubjectIdForUpdate(subjectId) == null) {
            throw new com.wuling.common.exception.BusinessException(
                    com.wuling.common.api.ResultCode.BAD_REQUEST, "收益账户尚未建立");
        }
    }

    /**
     * 个人推广收益按真实来源渠道单独计算。易宝仅已成功分到子商户的净订单份额可提；
     * 资金渠道未确认的订单及尚未真实划转到子商户的易宝分红，不作为可提现余额。
     */
    public long promotionWithdrawable(Long subjectId, String payoutChannel) {
        if (subjectId == null || payoutChannel == null) return 0L;
        if ("MOCK".equalsIgnoreCase(payoutChannel)) return mockWithdrawAllowed(subjectId)?Math.max(0L,totalAvailable(subjectId)):0L;
        if (!isRealChannel(payoutChannel)) return 0L;
        if (hasFundingHold(subjectId)) return 0L;
        return Math.max(0L, Math.min(totalAvailable(subjectId), promotionChannelNet(subjectId, payoutChannel)));
    }

    /** 审核中的提现已计入占用额，校验该渠道是否仍能覆盖全部已承诺资金。 */
    public boolean promotionWithdrawalCovered(Long subjectId, String payoutChannel) {
        if (subjectId == null || payoutChannel == null) return false;
        if ("MOCK".equalsIgnoreCase(payoutChannel)) return mockWithdrawAllowed(subjectId);
        if (!isRealChannel(payoutChannel)) return false;
        return !hasFundingHold(subjectId) && promotionChannelNet(subjectId, payoutChannel) >= 0;
    }

    /** 未追回、未退回或商编待核证的资金不得在另一渠道再次释放。 */
    public boolean hasFundingHold(Long subjectId) {
        if (subjectId == null || hasPendingPromotionRefund(subjectId) || hasPendingOrderRefund(subjectId)
                || hasRefundHistoryConflict(subjectId) || hasBalancePayReview(subjectId) || hasDirectDivideReview(subjectId) || hasUnattributedWithdrawal(subjectId) || hasPayoutConflict(subjectId) || hasUnsettledPlatformFees(subjectId)) return true;
        if (fundRecovery != null && fundRecovery.hasOpenRecovery(subjectId)) return true;
        if (storedValueFunding != null && storedValueFunding.hasPendingReturnForSubject(subjectId)) return true;
        return dividendFunding != null && dividendFunding.pendingReturnForSubject(subjectId) > 0L;
    }

    private boolean isRealChannel(String channel) {
        return SettlementRecord.CHANNEL_WXPAY.equalsIgnoreCase(channel) || SettlementRecord.CHANNEL_YEEPAY.equalsIgnoreCase(channel);
    }

    private boolean hasPendingPromotionRefund(Long subjectId) {
        if (promotionJdbc == null) return false;
        Long pending = promotionJdbc.queryForObject(
                "select count(*) from refund r join orders o on o.id=r.order_id "
                        + "join split_snapshot s on s.order_id=o.id and s.deleted=0 "
                        + "left join promotion_refund_posting p on CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) "
                        + "where r.deleted=0 and s.promotion_rule_version is not null "
                        + "and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund f where CAST(f.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) and f.order_id=o.id)) "
                        + "or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) "
                        + "and (r.status='REFUNDING' or (r.status='SUCCESS' and p.refund_no is null)) "
                        + "and (s.promotion_owner_subject_id=? or exists(select 1 from settlement_record sr where sr.order_id=o.id and sr.subject_id=? and sr.deleted=0) "
                        + "or exists(select 1 from promotion_dividend_batch b "
                        + "join promotion_dividend_detail d on d.batch_id=b.id where b.stat_date=s.promotion_completed_date and d.subject_id=?))",
                Long.class, subjectId, subjectId, subjectId);
        return pending != null && pending > 0;
    }

    /** 普通订单退款与推广退款均先于异步冲正，期间不释放任何渠道余额。 */
    private boolean hasPendingOrderRefund(Long subjectId) {
        if (promotionJdbc == null) return false;
        Long pending = promotionJdbc.queryForObject("select count(*) from refund r join orders o on o.id=r.order_id "
                + "join split_snapshot s on s.order_id=r.order_id and s.deleted=0 "
                + "join settlement_record sr on sr.order_id=r.order_id and sr.subject_id=? and sr.deleted=0 "
                + "left join fund_order_refund_target f on CAST(f.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) "
                + "where r.deleted=0 and s.promotion_rule_version is null and (r.status='REFUNDING' or "
                + "(r.status='SUCCESS' and f.refund_no is null and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) and i.order_id=o.id)) "
                + "or (o.funding_settlement_paid is null and r.complete_time>=s.create_time "
                + "and r.complete_time>= (select case when sr.fund_channel='STORED_VALUE' then effective_time "
                + "else order_refund_effective_time end from funding_hardening_cutover where id=1)))))", Long.class, subjectId);
        return pending != null && pending > 0L;
    }

    /** 储值支付扣款/补偿证据冲突时，只冻结该订单结算主体与相关当日分红参与者。 */
    private boolean hasBalancePayReview(Long subjectId) {
        if (promotionJdbc==null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from balance_pay_intent i join orders o on o.order_no=i.order_no and o.deleted=0 "
                + "where i.status='REVIEW' and i.deleted=0 and (exists(select 1 from settlement_record r where r.order_id=o.id and r.subject_id=? and r.deleted=0) "
                + "or exists(select 1 from split_snapshot s join promotion_dividend_batch b on b.stat_date=s.promotion_completed_date "
                + "join promotion_dividend_detail d on d.batch_id=b.id where s.order_id=o.id and s.deleted=0 and s.promotion_rule_version is not null "
                + "and d.subject_id=? and exists(select 1 from settlement_record sr where sr.order_id=o.id and sr.deleted=0)))",Long.class,subjectId,subjectId);
        return count!=null && count>0;
    }

    /** 历史已付或在途提现资金归属完全未知时，不能释放另一渠道并依赖全局可用额兜底。 */
    private boolean hasUnattributedWithdrawal(Long subjectId) {
        if (promotionJdbc == null) return false;
        Long count = promotionJdbc.queryForObject("select count(*) from withdrawal where subject_id=? and deleted=0 "
                + "and status in ('APPLIED','AUDITING','APPROVED','PROCESSING','PAID') "
                + "and (coalesce(nullif(fund_channel,''),nullif(payout_channel,''),'UNKNOWN') not in ('WXPAY','YEEPAY','MOCK') "
                + "or (nullif(fund_channel,'') is not null and nullif(payout_channel,'') is not null and fund_channel<>payout_channel))", Long.class, subjectId);
        return count != null && count > 0L;
    }

    private boolean hasPayoutConflict(Long subjectId) {
        if (promotionJdbc == null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from withdrawal_payout_conflict where subject_id=? and status='OPEN'",Long.class,subjectId);
        if (count != null && count > 0L) return true;
        // 已解冻提现被渠道明确重新报告为非终态或金额异常时，等待核对，不能把资金再发放。
        Long uncertain=promotionJdbc.queryForObject("select count(*) from withdrawal_dispatch_task t join withdrawal w on w.id=t.withdrawal_id "
                + "where w.subject_id=? and w.deleted=0 and t.state in ('SUCCESS','FAIL') and t.last_error='终态复查渠道状态或金额凭证异常'",Long.class,subjectId);
        return uncertain!=null && uncertain>0L;
    }

    private boolean hasRefundHistoryConflict(Long subjectId) {
        if (promotionJdbc==null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from refund_dispatch_history h left join split_snapshot s on CAST(s.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) and s.deleted=0 "
                + "where h.review_status='CONFLICT' and (s.promotion_owner_subject_id=? "
                + "or exists(select 1 from settlement_record r where CAST(r.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) and r.subject_id=? and r.deleted=0) "
                + "or exists(select 1 from promotion_dividend_batch b join promotion_dividend_detail d on d.batch_id=b.id where b.stat_date=s.promotion_completed_date and d.subject_id=?))",
                Long.class,subjectId,subjectId,subjectId);
        return count!=null && count>0;
    }

    private boolean hasDirectDivideReview(Long subjectId) {
        if (promotionJdbc==null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from settlement_record r left join split_snapshot s on s.order_id=r.order_id and s.deleted=0 "
                + "where r.deleted=0 and r.fund_channel='YEEPAY' and r.divide_status='REVIEW' and (r.subject_id=? or exists(select 1 from promotion_dividend_batch b "
                + "join promotion_dividend_detail d on d.batch_id=b.id where b.stat_date=s.promotion_completed_date and d.subject_id=?))",Long.class,subjectId,subjectId);
        return count!=null && count>0;
    }

    private boolean isPlatform(Long subjectId) {
        if (promotionJdbc==null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from biz_subject where id=? and deleted=0 and subject_type='PLATFORM'",Long.class,subjectId);
        return count!=null && count>0L;
    }

    /** 平台承担的流水手续费未知或尚未入账时，平台余额展示也保持待核证。 */
    private boolean hasUnsettledPlatformFees(Long subjectId) {
        if (!isPlatform(subjectId)) return false;
        Long count=promotionJdbc.queryForObject("select (select count(*) from promotion_dividend_fund_request where direction='PAY' "
                + "and (status in ('READY','PROCESSING','REVIEW') or (status in ('SUCCESS','FAIL') and channel_no is not null and (fee_fen is null or (fee_fen>0 and fee_posted=0))))) "
                + "+ (select count(*) from stored_value_fund_transfer where operation='PAY' "
                + "and (status in ('READY','PROCESSING','REVIEW') or (status in ('SUCCESS','FAIL') and channel_no is not null and (fee_amount is null or (fee_amount>0 and fee_posted=0))))) "
                + "+ (select count(*) from stored_value_recharge_collect where status='SUCCESS' and (receipt_fee_amount is null or (receipt_fee_amount>0 and fee_posted=0)))",Long.class);
        return count==null || count>0L;
    }

    private long platformYeepayFees(Long subjectId) {
        if (!isPlatform(subjectId)) return 0L;
        String merchant=merchantConfig==null?null:merchantConfig.platformMerchantNo();
        if (merchant==null || merchant.isBlank()) return Long.MAX_VALUE;
        Long total=promotionJdbc.queryForObject("select coalesce((select sum(fee_fen) from promotion_dividend_fund_request where merchant_no=? and direction='PAY' and fee_posted=1),0) "
                + "+ coalesce((select sum(fee_amount) from stored_value_fund_transfer where merchant_no=? and operation='PAY' and fee_posted=1),0) "
                + "+ coalesce((select sum(receipt_fee_amount) from stored_value_recharge_collect where merchant_no=? and fee_posted=1),0)",Long.class,merchant,merchant,merchant);
        return total==null?Long.MAX_VALUE:Math.max(0L,total);
    }

    private long promotionChannelNet(Long subjectId, String payoutChannel) {
        String channel = payoutChannel.toUpperCase(java.util.Locale.ROOT);
        if (!SettlementRecord.CHANNEL_WXPAY.equals(channel) && !SettlementRecord.CHANNEL_YEEPAY.equals(channel)) return -1L;
        var query = new LambdaQueryWrapper<SettlementRecord>()
                .eq(SettlementRecord::getSubjectId, subjectId)
                .eq(SettlementRecord::getStatus, LedgerService.SETTLE_SETTLED)
                .eq(SettlementRecord::getFundChannel, channel);
        boolean yeepay = SettlementRecord.CHANNEL_YEEPAY.equals(channel);
        if (yeepay) query.eq(SettlementRecord::getDivideStatus, SettlementRecord.DIVIDE_SUCCESS);
        long earned = 0L;
        for (SettlementRecord row : settlementRecordMapper.selectList(query)) {
            // settlement_record.amount 已是冲正净额；refundedAmount 是累计审计值，不应再扣一次。
            long net = Math.max(0L, nz(row.getAmount()));
            if (yeepay) net = confirmedDirectYeepay(row, subjectId);
            else if (!confirmedDirectWechat(row)) net = 0L;
            earned = Math.addExact(earned, net);
        }
        if (!yeepay && promotionJdbc != null) {
            Long wxDividend = merchantConfig == null ? promotionJdbc.queryForObject(
                    "select coalesce(sum(coalesce((select a.wx_amount from promotion_dividend_adjustment a "
                            + "where a.detail_id=d.id order by a.id desc limit 1),d.wx_amount)),0) "
                            + "from promotion_dividend_detail d join promotion_dividend_batch b on b.id=d.batch_id "
                            + "where d.subject_id=? and b.status='SETTLED'", Long.class, subjectId) : confirmedWechatDividend(subjectId);
            earned = Math.addExact(earned, Math.max(0L, nz(wxDividend)));
        }
        if (yeepay && dividendFunding != null) {
            earned = Math.addExact(earned, dividendFunding.confirmedForSubject(subjectId));
        }
        if (storedValueFunding != null) {
            earned = Math.addExact(earned, storedValueFunding.confirmedNet(subjectId, channel));
        }
        if (yeepay) earned=Math.max(0L,earned-platformYeepayFees(subjectId));
        List<Withdrawal> occupied = withdrawalMapper.selectList(new LambdaQueryWrapper<Withdrawal>()
                .eq(Withdrawal::getSubjectId, subjectId)
                .and(w -> w.eq(Withdrawal::getFundChannel, channel)
                        .or(fallback -> fallback.and(unknown -> unknown.isNull(Withdrawal::getFundChannel).or().eq(Withdrawal::getFundChannel, ""))
                                .eq(Withdrawal::getPayoutChannel, channel)))
                .in(Withdrawal::getStatus, List.of(WithdrawalService.APPLIED, WithdrawalService.AUDITING,
                        WithdrawalService.APPROVED, WithdrawalService.PROCESSING, WithdrawalService.PAID)));
        long taken = occupied.stream().filter(w -> belongsToCurrentPayoutPool(w, channel, subjectId)).mapToLong(w -> nz(w.getAmount())).sum();
        return earned - taken;
    }

    /** 日分红旧批次的微信资金池只有在当日全部微信来源的原商编可核实时才释放。 */
    private long confirmedWechatDividend(Long subjectId) {
        String merchant=merchantConfig.wxMerchantNo();
        if (merchant==null || merchant.isBlank()) return 0;
        var details=promotionJdbc.queryForList("select b.stat_date,coalesce((select a.wx_amount from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.wx_amount) wx_amount "
                + "from promotion_dividend_detail d join promotion_dividend_batch b on b.id=d.batch_id where d.subject_id=? and b.status='SETTLED'",subjectId);
        long result=0;
        for(var detail:details) {
            long amount=((Number)detail.get("wx_amount")).longValue();
            if (amount<=0) continue;
            var orders=promotionJdbc.queryForList("select distinct s.order_id, s.order_no, r.fund_channel from split_snapshot s join settlement_record r on r.order_id=s.order_id "
                    + "where s.promotion_completed_date=? and s.deleted=0 and r.deleted=0 and r.status='SETTLED' and r.fund_channel in ('WXPAY','STORED_VALUE')",detail.get("stat_date"));
            boolean proven=!orders.isEmpty();
            for(var order:orders) {
                if ("WXPAY".equals(order.get("fund_channel"))) {
                    if (!confirmedDirectPayment(String.valueOf(order.get("order_no")),"WXPAY",merchant)) {proven=false;break;}
                } else {
                    if (storedValueFunding==null) {proven=false;break;}
                    long orderId=((Number)order.get("order_id")).longValue();
                    var expected=storedValueFunding.confirmedOrderNet(orderId).stream().filter(n->"WXPAY".equals(n.channel())).findFirst().orElse(null);
                    var current=storedValueFunding.confirmedWechatOrderNet(orderId,merchant);
                    if (expected==null || expected.paid()!=current.paid() || expected.platform()!=current.platform()) {proven=false;break;}
                }
            }
            if (proven) result=Math.addExact(result,amount);
        }
        return result;
    }

    /**
     * 该主体在易宝渠道的可提现额（分）。
     *
     * <p>已分账成功的结算记录 − 已发起的易宝提现（含处理中与已到账）。
     * 提现成功时结算记录并不会被删除，所以必须扣减在途与已完成的提现，
     * 否则同一笔钱可以重复提。
     */
    public long yeepayWithdrawable(Long subjectId) {
        if (subjectId == null || hasFundingHold(subjectId)) {
            return 0L;
        }
        long available = yeepayChannelNet(subjectId);
        if (available < 0) {
            // 理论上不该出现；出现说明账实不符，记 warn 供运营核查，但不阻断提现流程
            log.warn("易宝渠道可提现额为负，需核查 subjectId={} net={}", subjectId, available);
            return 0L;
        }
        return Math.min(available, Math.max(0L, totalAvailable(subjectId)));
    }

    private long yeepayChannelNet(Long subjectId) {
        long divided = sumDividedSettled(subjectId);
        if (storedValueFunding != null) divided = Math.addExact(divided,
                storedValueFunding.confirmedNet(subjectId, SettlementRecord.CHANNEL_YEEPAY));
        divided=Math.max(0L,divided-platformYeepayFees(subjectId));
        return divided - sumYeepayWithdrawals(subjectId);
    }

    /**
     * 该主体在微信渠道的可提现额（分）。
     *
     * <p><b>算法</b>：总可用余额 − 易宝渠道尚可提的部分。
     *
     * <p><b>关键前提（决定此处不能简化）</b>：提现申请时 {@code FREEZE}
     * 立即把 available 转入 frozen，所以 {@code available_balance}
     * 已扣除所有在途与已完成的提现。<b>但</b>{@code sumDividedSettled}
     * 统计的是「已分到易宝子商户」的金额，这部分在本地账上仍记为收入
     * （易宝的钱由平台代收），尚未从 available 扣除。
     *
     * <p>逐场景验证（总收入 1000：易宝 600、微信 400）：
     * <pre>
     * 场景 A：易宝已分账、未提现
     *   available = 1000, yeepayWithdrawable = 600 − 0 = 600
     *   wx = 1000 − 600 = 400   ✓
     *
     * 场景 B：易宝已分账、提现 600 已成功（WITHDRAW 扣 frozen）
     *   available = 400,  yeepayWithdrawable = 600 − 600 = 0
     *   wx = 400 − 0 = 400      ✓
     *
     * 场景 C：易宝已分账、提现 600 被驳回（UNFREEZE 回 available）
     *   available = 1000, yeepayWithdrawable = 600 − 0 = 600（FAILED 不计入）
     *   wx = 1000 − 600 = 400   ✓
     * </pre>
     * 三种场景均正确。因此这里<b>必须</b>用 {@code yeepayWithdrawable}
     * （已扣提现单）而不是裸的 {@code sumDividedSettled}：
     * 后者会在场景 B 算成 {@code 400 − 600 = −200 → 0}，把微信真实可提的 400 抹掉。
     */
    public long wxpayWithdrawable(Long subjectId) {
        if (subjectId == null || hasFundingHold(subjectId)) {
            return 0L;
        }
        long total = totalAvailable(subjectId);
        if (merchantConfig != null) return Math.max(0L, Math.min(total, promotionChannelNet(subjectId, SettlementRecord.CHANNEL_WXPAY)));
        long yeepay = Math.max(0L, yeepayChannelNet(subjectId));
        long unconfirmed = unconfirmedOtherFunds(subjectId);
        return Math.max(0L, total - yeepay - unconfirmed);
    }

    private long unconfirmedOtherFunds(Long subjectId) {
        long unconfirmed = storedValueFunding == null ? 0L : storedValueFunding.unconfirmedNet(subjectId);
        List<SettlementRecord> records = settlementRecordMapper.selectList(new LambdaQueryWrapper<SettlementRecord>()
                .eq(SettlementRecord::getSubjectId, subjectId)
                .eq(SettlementRecord::getStatus, LedgerService.SETTLE_SETTLED)
                .in(SettlementRecord::getFundChannel, SettlementRecord.CHANNEL_YEEPAY, "UNKNOWN"));
        for (SettlementRecord record : records) {
            long net = Math.max(0L, nz(record.getAmount()));
            long confirmed = SettlementRecord.CHANNEL_YEEPAY.equals(record.getFundChannel())
                    && SettlementRecord.DIVIDE_SUCCESS.equals(record.getDivideStatus())
                    ? Math.min(net, record.getDividedAmount() == null ? net : Math.max(0L, record.getDividedAmount())) : 0L;
            unconfirmed = Math.addExact(unconfirmed, net - confirmed);
        }
        return unconfirmed;
    }

    /** 普通收益账户已冻结的提现仍须由对应渠道资金覆盖。 */
    public boolean withdrawalCovered(Long subjectId, String payoutChannel) {
        if (subjectId == null || payoutChannel == null || hasFundingHold(subjectId)) return false;
        if (SettlementRecord.CHANNEL_YEEPAY.equalsIgnoreCase(payoutChannel)) {
            return yeepayChannelNet(subjectId) >= 0L;
        }
        if (SettlementRecord.CHANNEL_WXPAY.equalsIgnoreCase(payoutChannel)) {
            if (merchantConfig != null) return promotionChannelNet(subjectId, SettlementRecord.CHANNEL_WXPAY) >= 0;
            return totalAvailable(subjectId) >= Math.max(0L, yeepayChannelNet(subjectId)) + unconfirmedOtherFunds(subjectId);
        }
        return "MOCK".equalsIgnoreCase(payoutChannel);
    }

    /**
     * 渠道余额自洽性检查。
     *
     * <p>正常情况下 {@code 微信可提现 + 易宝可提现} 应等于总可用余额。
     * 不等说明存在「已核销未分账」的易宝订单（易宝侧有、本地已计收入），
     * 或存在账实不符，记 warn 供运营核查。不抛异常、不阻断提现。
     */
    public void reconcileCheck(Long subjectId) {
        if (subjectId == null) {
            return;
        }
        long total = totalAvailable(subjectId);
        long yeepay = yeepayWithdrawable(subjectId);
        long wx = wxpayWithdrawable(subjectId);
        long sum = wx + yeepay;
        if (sum != total) {
            log.warn("渠道余额不自洽待核查 subjectId={} total={} wx={} yeepay={} diff={}",
                    subjectId, total, wx, yeepay, total - sum);
        }
    }

    /** 主体账户的可用余额（分）；无账户返回 0。 */
    public long totalAvailable(Long subjectId) {
        if (subjectId == null) {
            return 0L;
        }
        com.wuling.finance.entity.SubjectAccount account = subjectAccountMapper.selectOne(
                new LambdaQueryWrapper<com.wuling.finance.entity.SubjectAccount>()
                        .eq(com.wuling.finance.entity.SubjectAccount::getSubjectId, subjectId)
                        .last("limit 1"));
        return account == null ? 0L : nz(account.getAvailableBalance());
    }

    /** 模拟提现只允许模拟资金主体，避免线上关闭真实通道后将历史真实权益记为假到账。 */
    public boolean mockWithdrawAllowed(Long subjectId) {
        if (subjectId==null || promotionJdbc==null || hasFundingHold(subjectId)) return false;
        Long nonMock=promotionJdbc.queryForObject("select (select count(*) from settlement_record where subject_id=? and deleted=0 "
                + "and (fund_channel is null or fund_channel<>'MOCK') and (amount<>0 or coalesce(original_amount,0)<>0)) "
                + "+ (select count(*) from promotion_dividend_detail where subject_id=? and (wx_amount>0 or yeepay_amount>0)) "
                + "+ (select count(*) from promotion_dividend_adjustment a join promotion_dividend_detail d on d.id=a.detail_id where d.subject_id=? and (a.wx_amount>0 or a.yeepay_amount>0)) "
                + "+ (select count(*) from withdrawal where subject_id=? and deleted=0 and (fund_channel in ('WXPAY','YEEPAY') or payout_channel in ('WXPAY','YEEPAY')) "
                + "and status in ('APPLIED','AUDITING','APPROVED','PROCESSING','PAID'))",Long.class,subjectId,subjectId,subjectId,subjectId);
        return nonMock!=null && nonMock==0L;
    }

    /** 已分账成功的结算记录合计（扣除已冲正部分）。 */
    private long sumDividedSettled(Long subjectId) {
        List<SettlementRecord> records = settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getSubjectId, subjectId)
                        .eq(SettlementRecord::getStatus, LedgerService.SETTLE_SETTLED)
                        .eq(SettlementRecord::getDivideStatus, SettlementRecord.DIVIDE_SUCCESS));
        long sum = 0L;
        for (SettlementRecord record : records) {
            if ("STORED_VALUE".equals(record.getFundChannel())) continue;
            if (merchantConfig != null) {
                sum = Math.addExact(sum, confirmedDirectYeepay(record, subjectId));
                continue;
            }
            long net = Math.max(0L, nz(record.getAmount()));
            if (record.getDividedAmount() != null) net = Math.min(net, Math.max(0L, record.getDividedAmount()));
            sum = Math.addExact(sum, net);
        }
        return sum;
    }

    /** 该主体已发起的易宝提现合计（含 PROCESSING / PAID，不含 FAILED / REJECTED）。 */
    private long sumYeepayWithdrawals(Long subjectId) {
        List<Withdrawal> withdrawals = withdrawalMapper.selectList(
                new LambdaQueryWrapper<Withdrawal>()
                        .eq(Withdrawal::getSubjectId, subjectId)
                        .and(w -> w.eq(Withdrawal::getFundChannel, WithdrawalService.PAYOUT_CHANNEL_YEEPAY)
                                .or(fallback -> fallback.and(unknown -> unknown.isNull(Withdrawal::getFundChannel).or().eq(Withdrawal::getFundChannel, ""))
                                        .eq(Withdrawal::getPayoutChannel, WithdrawalService.PAYOUT_CHANNEL_YEEPAY)))
                        .in(Withdrawal::getStatus, List.of(
                                WithdrawalService.APPLIED,
                                WithdrawalService.AUDITING,
                                WithdrawalService.APPROVED,
                                WithdrawalService.PROCESSING,
                                WithdrawalService.PAID)));
        long sum = 0L;
        for (Withdrawal w : withdrawals) {
            if (belongsToCurrentPayoutPool(w, SettlementRecord.CHANNEL_YEEPAY, subjectId)) sum += nz(w.getAmount());
        }
        return sum;
    }

    private long confirmedDirectYeepay(SettlementRecord record,Long subjectId) {
        long amount = Math.min(Math.max(0L,nz(record.getAmount())),Math.max(0L,nz(record.getDividedAmount())));
        if (merchantConfig == null) return amount;
        String payer = merchantConfig.platformMerchantNo();
        String receiver = currentYeepayReceiver(subjectId);
        if (payer == null || receiver == null || !payer.equals(record.getDivideMerchantNo())
                || !receiver.equals(record.getDivideReceiverNo()) || record.getYeepayDivideDetailNo() == null
                || record.getYeepayDivideDetailNo().isBlank() || !SettlementRecord.CHANNEL_YEEPAY.equals(record.getFundChannel())) return 0L;
        if (!confirmedDirectPayment(record.getOrderNo(),"YEEPAY",payer)) return 0L;
        return amount;
    }

    private String currentYeepayReceiver(Long subjectId) {
        if (onboard == null || subjectId == null || !onboard.isOnboarded(subjectId)) return null;
        return onboard.yeepayMerchantNo(subjectId);
    }

    private boolean confirmedDirectWechat(SettlementRecord record) {
        if (merchantConfig == null) return true;
        return confirmedDirectPayment(record.getOrderNo(),"WXPAY",merchantConfig.wxMerchantNo());
    }

    private boolean confirmedDirectPayment(String orderNo,String channel,String merchant) {
        if (merchant == null || promotionJdbc == null || orderNo == null) return false;
        Long paid = promotionJdbc.queryForObject("select case when count(*)=1 and "
                + "sum(case when channel=? and fund_merchant_no=? and transaction_id is not null and transaction_id<>'' then 1 else 0 end)=1 "
                + "then 1 else 0 end from payment where order_no=? and deleted=0 "
                + "and standard_status in ('PAID','REFUNDING','REFUNDED') and (biz_type='ORDER' or biz_type is null)",Long.class,channel,merchant,orderNo);
        return paid != null && paid == 1L;
    }

    private boolean belongsToCurrentPayoutPool(Withdrawal withdrawal,String channel,Long subjectId) {
        if (merchantConfig == null || withdrawal.getPayeeSnapshot() == null) return true;
        try {
            String current = SettlementRecord.CHANNEL_YEEPAY.equals(channel) ? currentYeepayReceiver(subjectId) : merchantConfig.wxMerchantNo();
            String stored = json.readTree(withdrawal.getPayeeSnapshot()).path(SettlementRecord.CHANNEL_YEEPAY.equals(channel)
                    ? "yeepayMerchantNo" : "wxMerchantNo").asText("");
            // 缺少历史账户快照的提现仍作为占用保守扣除。
            return stored.isBlank() || current == null || current.equals(stored);
        } catch (Exception e) { return true; }
    }

    private long nz(Long value) {
        return value == null ? 0L : value;
    }
}
