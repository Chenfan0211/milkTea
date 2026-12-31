package com.wuling.finance.service;

import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 业务资金目标来自原始批次与渠道凭证；当前商编仅参与可提资格判断。 */
@Service
public class StoredValueSettlementFundingService {
    private final JdbcTemplate jdbc;
    private final YeepayConfigReader config;
    private final MerchantOnboardService onboard;

    public StoredValueSettlementFundingService(JdbcTemplate jdbc, YeepayConfigReader config, MerchantOnboardService onboard) {
        this.jdbc = jdbc;
        this.config = config;
        this.onboard = onboard;
    }

    public record ChannelNet(String channel, long paid, long platform) { }
    record Amounts(long wx, long yp, long unknown) {
        long total() { return Math.addExact(Math.addExact(wx, yp), unknown); }
    }

    record Pool(String key, String channel, String merchant, Long lotId) { }
    record Part(Pool pool, long amount) { }
    record RecordFunding(long id, long orderId, long subjectId, long amount, Amounts target,
                         List<Part> parts, Map<String,Long> merchantActual, long ypPhysical, long ypPendingReturn,
                         long confirmedWx, long confirmedYp, boolean identityConflict, boolean platform) {
        long ypActual() { return merchantActual.values().stream().mapToLong(Long::longValue).sum(); }
        long merchantTarget(String merchant) {
            return parts.stream().filter(p -> "YEEPAY".equals(p.pool().channel()) && Objects.equals(p.pool().merchant(), merchant))
                    .mapToLong(Part::amount).sum();
        }
        long merchantActual(String merchant) { return merchantActual.getOrDefault(merchant, 0L); }
        long excessForMerchant(String merchant) { return Math.max(0L, merchantActual(merchant)-merchantTarget(merchant)); }
        long excessAcrossMerchants() { return merchantActual.keySet().stream().mapToLong(this::excessForMerchant).sum(); }
        long pendingRecovery() { return Math.max(ypPendingReturn, excessAcrossMerchants()); }
    }
    record OrderFunding(Amounts source, List<Part> sourceParts, List<RecordFunding> records, boolean matched, boolean sourceReview) { }
    private record SourceEvidence(List<Part> parts,boolean review) { }

    public long confirmedNet(long subjectId, String channel) {
        long sum = 0;
        for (RecordFunding record : forSubject(subjectId)) {
            if ("WXPAY".equalsIgnoreCase(channel)) sum = Math.addExact(sum, record.confirmedWx());
            else if ("YEEPAY".equalsIgnoreCase(channel)) sum = Math.addExact(sum, record.confirmedYp());
        }
        return sum;
    }

    /** 未归还旧资金或历史账户证据冲突时，不释放另一渠道上的新资金。 */
    public boolean hasPendingReturnForSubject(long subjectId) {
        return forSubject(subjectId).stream().anyMatch(r -> r.pendingRecovery() > 0 || r.identityConflict());
    }

    /** 包括迁移前无法归属来源的所有储值结算。 */
    public long unconfirmedNet(long subjectId) {
        return forSubject(subjectId).stream().mapToLong(r -> Math.max(0L, r.amount() - r.confirmedWx() - r.confirmedYp())).sum();
    }

    /** 本地权益的分红来源，历史商编变更不改变业务目标。 */
    public List<ChannelNet> confirmedOrderNet(long orderId) {
        OrderFunding funding = orderFunding(orderId);
        long platformWx = 0, platformYp = 0, platformUnknown = 0;
        for (RecordFunding r : funding.records()) {
            if (!r.platform()) continue;
            platformWx += r.target().wx();
            platformYp += r.target().yp();
            platformUnknown += r.amount() - r.target().wx() - r.target().yp();
        }
        return List.of(new ChannelNet("WXPAY", funding.source().wx(), platformWx),
                new ChannelNet("YEEPAY", funding.source().yp(), platformYp),
                new ChannelNet("UNKNOWN", funding.source().unknown(), platformUnknown));
    }

    /** 渠道资金预算仅使用指定出资商编的真实来源与平台份额。 */
    public ChannelNet confirmedYeepayOrderNet(long orderId, String sourceMerchantNo) {
        OrderFunding funding = orderFunding(orderId);
        if (!funding.matched() || funding.sourceReview() || sourceMerchantNo == null || sourceMerchantNo.isBlank()) return new ChannelNet("YEEPAY", 0, 0);
        long paid = funding.sourceParts().stream().filter(p -> "YEEPAY".equals(p.pool().channel()) && sourceMerchantNo.equals(p.pool().merchant()))
                .mapToLong(Part::amount).sum();
        long platform = funding.records().stream().filter(RecordFunding::platform).mapToLong(r -> r.merchantTarget(sourceMerchantNo)).sum();
        return new ChannelNet("YEEPAY", paid, platform);
    }

    /** 微信平台分红同样以充值本金的原收款商户为资金池。 */
    public ChannelNet confirmedWechatOrderNet(long orderId,String sourceMerchantNo) {
        OrderFunding funding=orderFunding(orderId);
        if (!funding.matched() || funding.sourceReview() || sourceMerchantNo==null || sourceMerchantNo.isBlank()) return new ChannelNet("WXPAY",0,0);
        long paid=funding.sourceParts().stream().filter(p->"WXPAY".equals(p.pool().channel()) && sourceMerchantNo.equals(p.pool().merchant())).mapToLong(Part::amount).sum();
        long platform=funding.records().stream().filter(RecordFunding::platform).flatMap(r->r.parts().stream())
                .filter(p->"WXPAY".equals(p.pool().channel()) && sourceMerchantNo.equals(p.pool().merchant())).mapToLong(Part::amount).sum();
        return new ChannelNet("WXPAY",paid,platform);
    }

    public List<Map<String,Object>> auditOrder(long orderId) {
        return orderFunding(orderId).records().stream().map(r -> Map.<String,Object>of(
                "subjectId", r.subjectId(), "settlementId", r.id(), "amount", r.amount(),
                "wxConfirmedAmount", r.confirmedWx(), "yeepayTargetAmount", r.target().yp(),
                "yeepayConfirmedAmount", r.confirmedYp(), "pendingAmount", Math.max(0, r.amount() - r.confirmedWx() - r.confirmedYp()),
                "pendingReturnAmount", r.pendingRecovery(), "identityConflict", r.identityConflict())).toList();
    }

    private List<RecordFunding> forSubject(long subjectId) {
        List<RecordFunding> result = new ArrayList<>();
        for (Long orderId : jdbc.queryForList("select distinct order_id from settlement_record where subject_id=? and fund_channel='STORED_VALUE' and deleted=0 and status in ('SETTLED','CANCELED')", Long.class, subjectId)) {
            orderFunding(orderId).records().stream().filter(r -> r.subjectId() == subjectId).forEach(result::add);
        }
        return result;
    }

    OrderFunding orderFunding(long orderId) {
        var rows = jdbc.queryForList("select r.id,r.subject_id,case when r.status='SETTLED' then r.amount else 0 end as amount,r.order_no,s.subject_type from settlement_record r "
                + "join biz_subject s on s.id=r.subject_id where r.order_id=? and r.fund_channel='STORED_VALUE' and r.deleted=0 and r.status in ('SETTLED','CANCELED') order by r.id", orderId);
        if (rows.isEmpty()) return new OrderFunding(new Amounts(0,0,0), List.of(), List.of(), true,false);
        String orderNo = (String) rows.get(0).get("order_no");
        long signedTotal = rows.stream().mapToLong(r -> number(r,"amount")).sum();
        long positiveTotal = rows.stream().mapToLong(r -> Math.max(0, number(r,"amount"))).sum();
        SourceEvidence evidence=sourceNet(orderNo);
        List<Part> source = evidence.parts();
        boolean matched = sum(source) == signedTotal;
        // 退款余额已恢复但结算目标未生效，整笔来源暂待核实，禁止依据差额调用渠道。
        if (!matched) source = signedTotal > 0 ? List.of(new Part(new Pool("UNKNOWN","UNKNOWN",null,null),signedTotal)) : List.of();
        List<Part> remaining = new ArrayList<>(source);
        long gap = positiveTotal - sum(remaining);
        if (gap > 0) remaining.add(new Part(new Pool(matched ? "PLATFORM_GAP" : "UNKNOWN_GAP", matched ? "GAP" : "UNKNOWN",null,null),gap));
        Map<Long,List<Part>> subsidies = matched ? confirmedSubsidies(orderNo) : Map.of();
        List<RecordFunding> records = new ArrayList<>();
        for (Map<String,Object> row : rows) {
            long amount = number(row,"amount");
            long subjectId = number(row,"subject_id");
            List<Part> target = allocateParts(Math.max(0L,amount), remaining);
            target = fillSubsidy(target, subsidies.get(subjectId));
            records.add(recordFunding(number(row,"id"),orderId,subjectId,amount,target,"PLATFORM".equals(row.get("subject_type")),matched,evidence.review()));
        }
        return new OrderFunding(amounts(source), List.copyOf(source), records, matched,evidence.review());
    }

    private RecordFunding recordFunding(long id,long orderId,long subjectId,long amount,List<Part> parts,boolean platform,boolean matched,boolean sourceReview) {
        Amounts target = amounts(parts);
        String merchant = config.platformMerchantNo();
        String receiver = platform ? merchant : onboard.isOnboarded(subjectId) ? onboard.yeepayMerchantNo(subjectId) : null;
        Map<String,Long> actual = new LinkedHashMap<>();
        long physical = 0, pendingReturn = 0;
        boolean identityConflict = sourceReview;
        if (platform) {
            for (Part p : parts) if ("YEEPAY".equals(p.pool().channel())) actual.merge(p.pool().merchant(),p.amount(),Long::sum);
        } else {
            var receipts = jdbc.queryForList("select merchant_no,receiver_no,operation,status,amount,credited_amount,debited_amount,detail_no,error_message "
                    + "from stored_value_fund_transfer where settlement_id=? and status in ('SUCCESS','REVIEW','PROCESSING','READY')", id);
            Map<String,Long> receiverNet = new LinkedHashMap<>();
            for (var row : receipts) {
                String payer = (String) row.get("merchant_no"), payee = (String) row.get("receiver_no");
                boolean pay = "PAY".equals(row.get("operation"));
                String status = (String) row.get("status");
                boolean current = Objects.equals(merchant,payer) && Objects.equals(receiver,payee) && merchant != null && receiver != null;
                if (("SUCCESS".equals(status) || "REVIEW".equals(status)) && row.get("detail_no") != null) {
                    long signed = pay ? number(row,"amount") : -number(row,"amount");
                    actual.merge(payer,signed,Long::sum);
                    if (!current) receiverNet.merge(payer+"|"+payee,signed,Long::sum);
                    if (current && "SUCCESS".equals(status)) physical += pay ? number(row,"credited_amount") : -number(row,"debited_amount");
                    if ("REVIEW".equals(status)) identityConflict = true;
                }
                if (!pay && ("PROCESSING".equals(status) || "READY".equals(status))) pendingReturn += number(row,"amount");
                if ("REVIEW".equals(status)) identityConflict = true;
                if (Objects.toString(row.get("error_message"),"").startsWith("原成功资金凭证反转")) identityConflict = true;
            }
            identityConflict |= receiverNet.values().stream().anyMatch(v -> v > 0);
        }
        long wx = parts.stream().filter(p -> "WXPAY".equals(p.pool().channel()) && config.wxMerchantNo()!=null && config.wxMerchantNo().equals(p.pool().merchant()))
                .mapToLong(Part::amount).sum();
        long ypTarget = parts.stream().filter(p -> "YEEPAY".equals(p.pool().channel()) && merchant != null && merchant.equals(p.pool().merchant()))
                .mapToLong(Part::amount).sum();
        boolean excess = actual.entrySet().stream().anyMatch(e -> e.getValue() > parts.stream()
                .filter(p -> "YEEPAY".equals(p.pool().channel()) && Objects.equals(p.pool().merchant(),e.getKey()))
                .mapToLong(Part::amount).sum());
        boolean blocked = !matched || identityConflict;
        long confirmedWx = blocked || pendingReturn > 0 || excess ? 0 : wx;
        long confirmedYp = blocked ? 0 : platform ? ypTarget : Math.min(ypTarget, Math.max(0L,physical-pendingReturn));
        return new RecordFunding(id,orderId,subjectId,amount,target,List.copyOf(parts),Map.copyOf(actual),physical,pendingReturn,confirmedWx,confirmedYp,identityConflict,platform);
    }

    private SourceEvidence sourceNet(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) return new SourceEvidence(List.of(),false);
        var amounts = jdbc.queryForList("select l.id as lot_id,l.source_channel,l.merchant_no,l.transaction_id,l.source_no, u.amount-u.returned_amount as net, "
                + "case when c.status in ('SUCCESS','REVIEW') and c.amount>0 and c.amount<=l.amount and c.merchant_no=l.merchant_no and c.detail_no is not null and c.channel_no is not null then c.amount else 0 end as collected,c.status as collect_status, "
                + "coalesce((select sum(prev_use.amount-coalesce((select sum(v.amount) from stored_value_funding_return v "
                + "where v.use_id=prev_use.id and v.released=1),0)) from stored_value_funding_use prev_use where prev_use.lot_id=l.id and prev_use.id<u.id),0) as prior_consumed, "
                + "case when exists(select 1 from payment p where CAST(p.order_no AS BINARY(512))=CAST(l.source_no AS BINARY(512)) and p.biz_type='STORED_VALUE' and p.deleted=0 and p.standard_status='PAID' "
                + "and CAST(UPPER(p.channel) AS BINARY(64))=CAST(UPPER(l.source_channel) AS BINARY(64)) and CAST(p.transaction_id AS BINARY(512))=CAST(l.transaction_id AS BINARY(512)) and p.amount=l.amount "
                + "and (p.fund_merchant_no is null or CAST(p.fund_merchant_no AS BINARY(256))=CAST(l.merchant_no AS BINARY(256)))) then 1 else 0 end as paid, "
                + "case when exists(select 1 from payment p where CAST(p.order_no AS BINARY(512))=CAST(l.source_no AS BINARY(512)) and p.biz_type='STORED_VALUE' and p.deleted=0 "
                + "and CAST(UPPER(p.channel) AS BINARY(64))=CAST(UPPER(l.source_channel) AS BINARY(64)) and CAST(p.transaction_id AS BINARY(512))=CAST(l.transaction_id AS BINARY(512)) and (p.standard_status in ('REFUNDING','REFUNDED') "
                + "or (p.fund_merchant_no is not null and CAST(p.fund_merchant_no AS BINARY(256))<>CAST(l.merchant_no AS BINARY(256))))) then 1 else 0 end as payment_conflict, "
                + "case when exists(select 1 from stored_value_funding_return v join stored_value_funding_use old_use on old_use.id=v.use_id "
                + "where old_use.lot_id=l.id and v.released=0 and v.source_epoch<=u.lot_epoch) then 1 else 0 end as pending_return "
                + ",case when exists(select 1 from stored_value_funding_return v join stored_value_funding_use old_use on old_use.id=v.use_id "
                + "join stored_value_txn old_pay on old_pay.id=old_use.pay_txn_id join orders old_order on old_pay.biz_no=concat('PAY:',old_order.order_no) "
                + "where old_use.lot_id=l.id and v.released=1 and (exists(select 1 from stored_value_fund_transfer tr where tr.order_id=old_order.id "
                + "and (tr.status='REVIEW' or tr.error_message like '原成功资金凭证反转%')) or exists(select 1 from refund_dispatch_history h "
                + "where CAST(h.order_no AS BINARY(256))=CAST(old_order.order_no AS BINARY(256)) and h.review_status='CONFLICT') or exists(select 1 from balance_pay_intent b "
                + "where b.order_no=old_order.order_no and b.deleted=0 and b.status='REVIEW'))) then 1 else 0 end as released_receipt_conflict "
                + "from stored_value_txn t join stored_value_funding_use u on u.pay_txn_id=t.id join stored_value_funding_lot l on l.id=u.lot_id "
                + "left join stored_value_recharge_collect c on c.source_no=l.source_no where t.biz_no=? and t.operation_type='PAY' and t.status='SUCCESS' order by u.id", "PAY:" + orderNo);
        List<Part> result = new ArrayList<>();
        Long conflicts=jdbc.queryForObject("select count(*) from refund_dispatch_history where order_no=? and review_status='CONFLICT'",Long.class,orderNo);
        Long intentReview=jdbc.queryForObject("select count(*) from balance_pay_intent where order_no=? and deleted=0 and status='REVIEW'",Long.class,orderNo);
        boolean review=conflicts!=null && conflicts>0 || intentReview!=null && intentReview>0;
        for (var row : amounts) {
            long net = number(row,"net"), lotId=number(row,"lot_id");
            String merchant=(String) row.get("merchant_no");
            if (net < 0) throw new IllegalStateException("储值资金来源出现负余额");
            boolean paid = number(row,"paid") == 1 && merchant != null && !merchant.isBlank();
            if(net>0 && ("REVIEW".equals(row.get("collect_status")) || number(row,"released_receipt_conflict")==1 || number(row,"payment_conflict")==1)) review=true;
            if (paid && "WXPAY".equals(row.get("source_channel")) && number(row,"pending_return") == 0) add(result,new Pool("LOT:"+lotId+":WX","WXPAY",merchant,lotId),net);
            else if (paid && "YEEPAY".equals(row.get("source_channel")) && number(row,"collected") > 0 && number(row,"pending_return") == 0) {
                long collected = Math.min(net, Math.max(0, number(row,"collected") - number(row,"prior_consumed")));
                add(result,new Pool("LOT:"+lotId+":YP","YEEPAY",merchant,lotId),collected);
                add(result,new Pool("LOT:"+lotId+":GAP","GAP",null,lotId),net-collected);
            } else add(result,new Pool("LOT:"+lotId+":UNKNOWN","UNKNOWN",null,lotId),net);
        }
        return new SourceEvidence(result,review);
    }

    private Map<Long,List<Part>> confirmedSubsidies(String orderNo) {
        Map<Long,List<Part>> result = new LinkedHashMap<>();
        for (var row : jdbc.queryForList("select id,subject_id,channel,payer_merchant_no,amount,confirmed_amount from funding_subsidy "
                + "where biz_no=? and status='CONFIRMED' and proof_no is not null and proof_no<>'' and approved_by is not null order by id", orderNo)) {
            String channel=(String)row.get("channel"), merchant=(String)row.get("payer_merchant_no");
            long amount=Math.min(number(row,"amount"),number(row,"confirmed_amount"));
            if (amount>0 && merchant!=null && !merchant.isBlank() && ("WXPAY".equals(channel) || "YEEPAY".equals(channel))) {
                result.computeIfAbsent(number(row,"subject_id"),k -> new ArrayList<>()).add(new Part(new Pool("SUBSIDY:"+number(row,"id"),channel,merchant,null),amount));
            }
        }
        return result;
    }

    private static List<Part> fillSubsidy(List<Part> target,List<Part> available) {
        if (available == null || available.isEmpty()) return target;
        List<Part> result=new ArrayList<>();
        for (Part part:target) {
            long remainder=part.amount();
            if ("GAP".equals(part.pool().channel())) {
                for(int i=0;i<available.size() && remainder>0;i++) {
                    Part proof=available.get(i);
                    long take=Math.min(proof.amount(),remainder);
                    add(result,proof.pool(),take);
                    available.set(i,new Part(proof.pool(),proof.amount()-take));
                    remainder-=take;
                }
            }
            add(result,part.pool(),remainder);
        }
        return result;
    }

    /** 调用方持有结算记录行锁。只在目标事实变化时写入新分配版本。 */
    long persistTargets(OrderFunding funding) {
        long revision=0;
        for (RecordFunding record:funding.records()) {
            List<Part> parts=record.parts().isEmpty()?List.of(new Part(new Pool("ZERO","UNKNOWN",null,null),0)):record.parts();
            var old=jdbc.queryForList("select source_key,target_amount,revision from stored_value_settlement_fund where settlement_id=? and status='CURRENT'",record.id());
            Map<String,Long> oldAmounts=new LinkedHashMap<>(), newAmounts=new LinkedHashMap<>();
            old.forEach(r -> oldAmounts.put((String)r.get("source_key"),number(r,"target_amount")));
            parts.forEach(p -> newAmounts.merge(p.pool().key(),p.amount(),Long::sum));
            long current=old.stream().mapToLong(r -> number(r,"revision")).max().orElse(0);
            if (!oldAmounts.equals(newAmounts)) {
                current++;
                jdbc.update("update stored_value_settlement_fund set status='SUPERSEDED' where settlement_id=? and status='CURRENT'",record.id());
                Map<String,Pool> pools=new LinkedHashMap<>();
                parts.forEach(p -> pools.put(p.pool().key(),p.pool()));
                for (var p:newAmounts.entrySet()) {
                    Pool pool=pools.get(p.getKey());
                    jdbc.update("insert into stored_value_settlement_fund(settlement_id,source_key,source_channel,payer_merchant_no,source_lot_id,target_amount,revision,status) values(?,?,?,?,?,?,?,'CURRENT')",
                            record.id(),pool.key(),pool.channel(),pool.merchant(),pool.lotId(),p.getValue(),current);
                }
            }
            revision=Math.max(revision,current);
        }
        return revision;
    }

    private static List<Part> allocateParts(long amount,List<Part> remaining) {
        if (amount==0) return List.of();
        long total=sum(remaining);
        if (amount<0 || amount>total) throw new IllegalArgumentException("储值结算金额超出渠道资金");
        long[] assigned=new long[remaining.size()];
        BigInteger[] remainder=new BigInteger[remaining.size()];
        long allocated=0;
        for(int i=0;i<remaining.size();i++){
            BigInteger[] division=BigInteger.valueOf(amount).multiply(BigInteger.valueOf(remaining.get(i).amount())).divideAndRemainder(BigInteger.valueOf(total));
            assigned[i]=division[0].longValueExact(); remainder[i]=division[1]; allocated+=assigned[i];
        }
        List<Integer> indices=new ArrayList<>();
        for(int i=0;i<remaining.size();i++)indices.add(i);
        indices.sort(Comparator.<Integer,BigInteger>comparing(i->remainder[i]).reversed().thenComparingInt(i->i));
        for(int i=0;i<amount-allocated;i++)assigned[indices.get(i)]++;
        List<Part> result=new ArrayList<>();
        for(int i=0;i<remaining.size();i++){
            Part part=remaining.get(i);
            add(result,part.pool(),assigned[i]);
            remaining.set(i,new Part(part.pool(),part.amount()-assigned[i]));
        }
        return result;
    }

    private static long sum(List<Part> parts) { return parts.stream().mapToLong(Part::amount).sum(); }

    private static Amounts amounts(List<Part> parts) {
        long wx=0,yp=0,unknown=0;
        for(Part p:parts){
            if("WXPAY".equals(p.pool().channel()))wx+=p.amount();
            else if("YEEPAY".equals(p.pool().channel()))yp+=p.amount();
            else unknown+=p.amount();
        }
        return new Amounts(wx,yp,unknown);
    }

    private static void add(List<Part> parts,Pool pool,long amount) { if(amount>0)parts.add(new Part(pool,amount)); }

    static Amounts allocate(long amount, Amounts capacity) {
        List<Part> remaining=new ArrayList<>(List.of(new Part(new Pool("WX","WXPAY",null,null),capacity.wx()),
                new Part(new Pool("YP","YEEPAY",null,null),capacity.yp()),new Part(new Pool("UNKNOWN","UNKNOWN",null,null),capacity.unknown())));
        return amounts(allocateParts(amount,remaining));
    }

    static long number(Map<String,Object> row, String key) {
        Object value = row.get(key);
        return value == null ? 0 : ((Number)value).longValue();
    }
}
