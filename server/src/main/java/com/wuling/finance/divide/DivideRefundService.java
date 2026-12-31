package com.wuling.finance.divide;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.finance.entity.ReconcileIssue;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.service.ReconcileService;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import com.wuling.subject.port.SubjectQueryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 退款归集明细的构造。
 *
 * <p><b>为什么需要归集</b>：订单若已分账，钱已在经营者子商户账户。
 * 退款时若不动那些钱，等于<b>平台替经营者垫付</b>；若经营者已提现，
 * 平台就再也拿不回来了。
 *
 * <p><b>关键设计变更</b>：早期实现是「先调独立 {@code divide/back}，再退款」。
 * 这是错的——易宝的 {@code trade/refund} <b>自带</b> {@code divideBackDetail}
 * 参数，一次请求即可完成「归集 + 退款」。分两次调会多一个失败点，
 * 且中间状态难处理。本服务因此只负责<b>构造参数</b>，不发起任何三方请求。
 *
 * <p><b>三种情况可在同一请求里混合出现</b>（已从易宝文档确认）：
 * <ul>
 *   <li>已分账的接收方 → {@code ledgerNo + amount + divideDetailNo}（归集回来）</li>
 *   <li>未分账的部分 → {@code ledgerNo + divBackAccountType=DIVIDE_ACCOUNT}
 *       （从待分账账户直接扣，最多一条）</li>
 *   <li>已提现的接收方 → 归集会失败，转平台垫付（记对账异常追偿）</li>
 * </ul>
 *
 * <p><b>两条互斥约束</b>（易宝文档明确）：
 * 归集明细<b>不得</b>带 {@code divBackAccountType}；
 * 收单商户明细<b>不得</b>带 {@code amount}，且最多一条。
 */
@Service
public class DivideRefundService {

    private static final Logger log = LoggerFactory.getLogger(DivideRefundService.class);

    /** {@code divBackAccountType} 取值：从待分账账户扣。 */
    private static final String BACK_ACCOUNT_DIVIDE = "DIVIDE_ACCOUNT";

    private final SettlementRecordMapper settlementRecordMapper;
    private final MerchantOnboardService onboardService;
    private final ReconcileService reconcileService;
    private final SubjectQueryPort subjectQueryPort;
    private final YeepayConfigReader yeepayConfigReader;
    private final boolean yeepayEnabled;

    public DivideRefundService(SettlementRecordMapper settlementRecordMapper,
                               MerchantOnboardService onboardService,
                               org.springframework.beans.factory.ObjectProvider<
                                       ReconcileService> reconcileServiceProvider,
                               SubjectQueryPort subjectQueryPort,
                               YeepayConfigReader yeepayConfigReader,
                               @Value("${app.pay.yeepay.channel:}") String yeepayChannel) {
        this.settlementRecordMapper = settlementRecordMapper;
        this.onboardService = onboardService;
        this.reconcileService = reconcileServiceProvider.getIfAvailable();
        this.subjectQueryPort = subjectQueryPort;
        // 平台商商编存 platform_profile.pay_config，与 trade-service 同源。
        // 不能再用 @Value 读环境变量：数据库配好了、环境变量没配时，
        // 归集明细的 ledgerNo 会变成空串，被易宝拒绝（历史缺陷）。
        this.yeepayConfigReader = yeepayConfigReader;
        this.yeepayEnabled = "yeepay".equalsIgnoreCase(
                yeepayChannel == null ? "" : yeepayChannel.trim());
    }

    /**
     * 构造退款的归集明细（{@code divideBackDetail}）。
     *
     * <p>返回 null 表示<b>整单未分账</b>，此时退款不需要任何归集参数——
     * 钱还在待分账账户，直接退即可（这是最简单也最常见的路径，
     * 尤其配合售后期冻结时）。
     *
     * @param orderId        订单 id
     * @param refundAmountFen 本次退款金额（分）
     * @param refundRatio    退款比例（万分比）；为 null 时按金额比例推算
     * @return 归集明细；整单未分账时返回 null
     */
    public List<Map<String, Object>> buildDivideBackDetail(Long orderId, long refundAmountFen,
                                                           Integer refundRatio) {
        return buildDivideBackDetail(orderId, refundAmountFen, refundRatio, null, null, null);
    }

    /**
     * 新商城退款提供本次各主体精确冲正额和平台冲正额（允许平台净额增加）。
     * 仅在旧订单未传精确份额时按退款比例计算。
     */
    public List<Map<String, Object>> buildDivideBackDetail(Long orderId, long refundAmountFen,
                                                           Integer refundRatio, Map<Long, Long> subjectRefundAmounts,
                                                           Long platformRefundAmount, String refundNo) {
        return buildDivideBackDetail(orderId,refundAmountFen,refundRatio,subjectRefundAmounts,platformRefundAmount,refundNo,null);
    }

    public List<Map<String, Object>> buildDivideBackDetail(Long orderId,long refundAmountFen,Integer refundRatio,
                                                           Map<Long,Long> subjectRefundAmounts,Long platformRefundAmount,
                                                           String refundNo,String originalMerchantNo) {
        if (!yeepayEnabled || orderId == null || refundAmountFen <= 0L) throw new IllegalStateException("易宝退款原交易或通道待核证");
        List<SettlementRecord> records = settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getOrderId, orderId)
                        .orderByAsc(SettlementRecord::getId));
        if (records.isEmpty()) {
            if (originalMerchantNo==null || originalMerchantNo.isBlank()) throw new IllegalStateException("退款原出资商编未核证");
            return null;
        }
        String orderNo = records.get(0).getOrderNo();
        List<String> issues = new ArrayList<>();
        long[] shortfall = {0L};
        Set<String> originalMerchants=new java.util.HashSet<>();
        if (originalMerchantNo!=null && !originalMerchantNo.isBlank()) originalMerchants.add(originalMerchantNo);
        for (SettlementRecord record:records) {
            if (record.getDivideMerchantNo()!=null && !record.getDivideMerchantNo().isBlank()) originalMerchants.add(record.getDivideMerchantNo());
        }
        if (originalMerchants.size()!=1) return unverified(orderNo,refundNo,refundAmountFen,"原支付商编与结算原商编缺失或冲突");
        String payer=originalMerchants.iterator().next();
        // 即使本次份额未涉及处理中接收方，整个订单的待分账资金也可能已被该请求扣减，须先确认原请求。
        if (records.stream().anyMatch(r -> SettlementRecord.DIVIDE_PROCESSING.equals(r.getDivideStatus())
                || "REVIEW".equals(r.getDivideStatus())
                || r.getFundChannel()!=null && !r.getFundChannel().isBlank() && !SettlementRecord.CHANNEL_YEEPAY.equals(r.getFundChannel()))) {
            return unverified(orderNo,refundNo,refundAmountFen,"订单分账仍待核证或渠道不一致");
        }
        List<RecordShare> shares = subjectRefundAmounts == null
                ? legacyShares(records, refundAmountFen, refundRatio)
                : exactShares(records, refundAmountFen, subjectRefundAmounts, platformRefundAmount, issues, shortfall);

        // trade/refund 的归集与退款是一笔请求，不把超过本次退款的收回额塞进该请求。
        // 高成本商品退款可能需要额外增加平台份额；超额部分记录待追偿/独立资金调整。
        long total = shares.stream().mapToLong(RecordShare::amount).sum();
        if (total<refundAmountFen) return unverified(orderNo,refundNo,refundAmountFen-total,"退款本金未被真实原结算净额覆盖");
        if (total > refundAmountFen) {
            shortfall[0] += total - refundAmountFen;
            issues.add("精确冲正总额超过本次渠道退款额，超额部分待单独处理");
            shares = distribute(shares, refundAmountFen);
        }

        Map<ReceiverDetail, Long> collections = new LinkedHashMap<>();
        boolean hasUndivided = false;
        boolean hasExternalDivide = records.stream().anyMatch(r->SettlementRecord.DIVIDE_SUCCESS.equals(r.getDivideStatus()));
        for (RecordShare share : shares) {
            SettlementRecord record = share.record();
            long amount = share.amount();
            if (amount <= 0L) continue;
            String status = record.getDivideStatus();
            if (!SettlementRecord.DIVIDE_SUCCESS.equals(status)) {
                hasUndivided = true;
                continue;
            }
            hasExternalDivide = true;
            String detailNo = record.getYeepayDivideDetailNo();
            String merchantNo = record.getDivideReceiverNo();
            if (detailNo == null || detailNo.isBlank() || merchantNo == null || merchantNo.isBlank()
                    || !payer.equals(record.getDivideMerchantNo()) || record.getDividedAmount()==null || record.getDividedAmount()<=0L) {
                return unverified(orderNo,refundNo,amount,"缺少原接收方、原出资商编或实际已分账金额和明细 recordId="+record.getId());
            }
            // 历史部分分账且曾退款，先前退款究竟从哪个账户归还无法仅凭本地净额推断。
            long refunded=Math.max(0L,nz(record.getRefundedAmount()));
            if (refunded>0L && record.getDividedAmount()<Math.addExact(remaining(record),refunded)) {
                return unverified(orderNo,refundNo,amount,"历史部分分账及退款的实际归集余额待核证 recordId="+record.getId());
            }
            long collectable = Math.min(amount,record.getDividedAmount());
            if (collectable > 0L) {
                collections.merge(new ReceiverDetail(merchantNo, detailNo), collectable, Math::addExact);
            }
            if (collectable < amount) {
                hasUndivided = true;
            }
        }

        List<Map<String, Object>> detail = new ArrayList<>();
        for (Map.Entry<ReceiverDetail, Long> collection : collections.entrySet()) {
            ReceiverDetail receiver = collection.getKey();
            var matchedRecords=records.stream().filter(r->receiver.detailNo().equals(r.getYeepayDivideDetailNo())
                    && receiver.merchantNo().equals(r.getDivideReceiverNo()) && SettlementRecord.DIVIDE_SUCCESS.equals(r.getDivideStatus())).toList();
            if (matchedRecords.size()>1) {
                String request=matchedRecords.get(0).getDivideRequestId();
                if (request==null || request.length()!=35 || !request.startsWith("DV2") || matchedRecords.stream().anyMatch(r->!request.equals(r.getDivideRequestId())
                        || r.getDivideRequestedAmount()==null || !r.getDivideRequestedAmount().equals(r.getDividedAmount()))) {
                    return unverified(orderNo,refundNo,collection.getValue(),"原分账明细号重复且未核证为合并份额");
                }
            }
            long original=matchedRecords.stream().mapToLong(r->nz(r.getDividedAmount())).sum();
            long net=matchedRecords.stream().mapToLong(this::remaining).sum();
            if (collection.getValue()>Math.min(original,net)) return unverified(orderNo,refundNo,collection.getValue(),"归集超出原明细或当前净额度");
            detail.add(Map.of("ledgerNo", receiver.merchantNo(),
                    "amount", fenToYuan(collection.getValue()), "divideDetailNo", receiver.detailNo()));
        }
        if (hasUndivided && hasExternalDivide) {
            // 完全未分账的新单可直接从待分账账户退；混合场景最多传一条无金额的收单商户明细。
            detail.add(Map.of("ledgerNo", payer, "divBackAccountType", BACK_ACCOUNT_DIVIDE));
        }
        if (shortfall[0] > 0L) {
            recordPlanningIssue(orderNo, refundNo, issues, shortfall[0]);
        }
        log.info("构造退款归集明细 orderId={} 归集明细数={} 含未分账={} 待核实={}分",
                orderId, collections.size(), hasUndivided, shortfall[0]);
        return detail.isEmpty() ? null : detail;
    }

    private record RecordShare(SettlementRecord record, long amount) { }
    private record ReceiverDetail(String merchantNo, String detailNo) { }

    private List<Map<String,Object>> unverified(String orderNo,String refundNo,long amount,String reason) {
        recordPlanningIssue(orderNo,refundNo,List.of(reason),amount);
        throw new IllegalStateException(reason);
    }

    /** 历史订单保留比例结算，amount 本身已扣减 refundedAmount，不能重复减。 */
    private List<RecordShare> legacyShares(List<SettlementRecord> records, long refundFen, Integer ratio) {
        long total = records.stream().mapToLong(this::remaining).sum();
        if (total <= 0L) return List.of();
        List<RecordShare> result = new ArrayList<>();
        for (SettlementRecord record : records) {
            long remaining = remaining(record);
            if (remaining > 0L) result.add(new RecordShare(record, remaining));
        }
        return distribute(result, Math.min(refundFen,total));
    }

    private List<RecordShare> exactShares(List<SettlementRecord> records, long refundAmountFen,
                                          Map<Long, Long> subjectAmounts, Long platformAmount,
                                          List<String> issues, long[] shortfall) {
        Map<Long, Long> targets = new LinkedHashMap<>(subjectAmounts);
        Long platformId = subjectQueryPort.findFirstByType("PLATFORM");
        if (platformAmount == null && platformId != null && !targets.containsKey(platformId)) {
            platformAmount = refundAmountFen - targets.values().stream().mapToLong(this::nz).sum();
        }
        if (platformAmount != null && platformId != null) {
            Long old = targets.put(platformId, platformAmount);
            if (old != null && !old.equals(platformAmount)) throw new IllegalArgumentException("平台退款份额重复且不一致");
        } else if (platformAmount != null && platformAmount > 0L) {
            shortfall[0] += platformAmount;
            issues.add("平台主体缺失");
        }
        Map<Long, List<RecordShare>> available = new LinkedHashMap<>();
        for (SettlementRecord record : records) {
            if (record.getSubjectId() != null && remaining(record) > 0L) {
                available.computeIfAbsent(record.getSubjectId(), key -> new ArrayList<>())
                        .add(new RecordShare(record, remaining(record)));
            }
        }
        List<RecordShare> result = new ArrayList<>();
        for (Map.Entry<Long, Long> target : targets.entrySet()) {
            if (target.getKey() == null || target.getValue() == null) throw new IllegalArgumentException("精确退款主体或金额缺失");
            long amount = target.getValue();
            if (amount < 0L && !target.getKey().equals(platformId)) throw new IllegalArgumentException("经营方退款份额不能为负");
            if (amount <= 0L) continue;
            List<RecordShare> rows = available.getOrDefault(target.getKey(), List.of());
            long total = rows.stream().mapToLong(RecordShare::amount).sum();
            if (amount > total) {
                shortfall[0] += amount - total;
                issues.add("精确退款超主体结算净余额 subjectId=" + target.getKey());
            }
            result.addAll(distribute(rows, Math.min(amount, total)));
        }
        return result;
    }

    /** 按同一主体各记录仍可冲正的份额分摊，最后一条吸收尾差，保证每条均不超出上限。 */
    private List<RecordShare> distribute(List<RecordShare> capacities, long requested) {
        long remainingCapacity = capacities.stream().mapToLong(RecordShare::amount).sum();
        long remainingTarget = Math.min(requested, remainingCapacity);
        List<RecordShare> result = new ArrayList<>();
        for (RecordShare row : capacities) {
            if (remainingTarget <= 0L) break;
            long amount = BigInteger.valueOf(remainingTarget).multiply(BigInteger.valueOf(row.amount()))
                    .divide(BigInteger.valueOf(remainingCapacity)).longValueExact();
            if (amount > 0L) result.add(new RecordShare(row.record(), amount));
            remainingTarget -= amount;
            remainingCapacity -= row.amount();
        }
        return result;
    }

    private long remaining(SettlementRecord record) {
        return "CANCELED".equals(record.getStatus()) ? 0L : Math.max(0L, nz(record.getAmount()));
    }

    private void recordPlanningIssue(String orderNo, String refundNo, List<String> issues, long shortfall) {
        log.warn("构造退款归集参数存在未覆盖资金 orderNo={} refundNo={} amount={} reason={}",
                orderNo, refundNo, shortfall, issues);
        if (reconcileService == null) return;
        try {
            reconcileService.recordOnce(ReconcileIssue.TYPE_DIVIDE_BACK_FAILED, orderNo, refundNo,
                    "归集参数未覆盖=" + shortfall + "分", String.join("；", issues) + "（需核实实际退款及追偿结果）", shortfall);
        } catch (Exception e) {
            log.warn("归集参数异常入池失败 orderNo={} refundNo={}", orderNo, refundNo);
        }
    }

    /**
     * 归集失败时记对账异常，供运营向经营者追偿。
     *
     * <p>由调用方（退款流程）在易宝返回归集失败时调用。
     *
     * @param orderNo    订单号
     * @param refundNo   退款单号
     * @param amountFen  平台垫付金额（分）
     * @param receivers  涉及的接收方商编
     * @param failReason 易宝返回的失败原因
     */
    public void recordCollectFailure(String orderNo, String refundNo, long amountFen,
                                     java.util.Set<String> receivers, String failReason) {
        if (reconcileService == null) {
            return;
        }
        try {
            reconcileService.recordOnce(
                    ReconcileIssue.TYPE_DIVIDE_BACK_FAILED,
                    orderNo, refundNo,
                    "应归集=" + amountFen + "分，接收方=" + receivers,
                    "归集失败：" + failReason + "（平台已垫付，需向经营者追偿）",
                    amountFen);
        } catch (Exception e) {
            log.error("归集失败写入对账池也失败 orderNo={} refundNo={} err={}",
                    orderNo, refundNo, e.getMessage());
        }
    }

    /**
     * 解析接收方商编。
     *
     * <p>平台主体的特殊处理：它就是平台商本身，没有入驻记录，
     * 直接用配置的平台商商编。
     */
    private String receiverMerchantNo(Long subjectId) {
        if (subjectId == null) {
            return null;
        }
        if (isPlatformSubject(subjectId)) {
            return platformMerchantNoOrDefault();
        }
        String merchantNo = onboardService.yeepayMerchantNo(subjectId);
        return merchantNo == null || merchantNo.isBlank() ? null : merchantNo;
    }

    private boolean isPlatformSubject(Long subjectId) {
        try {
            Long platformId = subjectQueryPort.findFirstByType("PLATFORM");
            return platformId != null && platformId.equals(subjectId);
        } catch (Exception e) {
            return false;
        }
    }

    private String platformMerchantNoOrDefault() {
        String value = yeepayConfigReader.platformMerchantNo();
        if (value == null || value.isBlank()) {
            // 归集明细缺 ledgerNo 会被易宝拒绝。这里记录告警并返回 null，
            // 由调用方（refund 构造）决定是否降级为「全额平台垫付 + 对账异常」，
            // 而不是把一个空串发给易宝换回一个看不懂的报错。
            log.warn("易宝平台商商编未配置（platform_profile.pay_config 缺 yeepayPlatformMerchantNo），"
                    + "退款归集将无法指定平台份额的 ledgerNo");
            return null;
        }
        return value;
    }

    /** 分 → 元（两位小数字符串，易宝要求）。 */
    private String fenToYuan(long fen) {
        return BigDecimal.valueOf(fen, 2).toPlainString();
    }

    private long nz(Long v) {
        return v == null ? 0L : v;
    }
}
