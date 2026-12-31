package com.wuling.finance.service;

import com.wuling.common.mq.event.MallPromotionMath;
import com.wuling.promotion.PromotionIdentityService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class PromotionDividendService {
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final PromotionIdentityService identities;
    private StoredValueSettlementFundingService storedValueFunding;
    private FundRecoveryService recoveries;

    public PromotionDividendService(JdbcTemplate jdbc, LedgerService ledger, PromotionIdentityService identities) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.identities = identities;
    }

    @Autowired
    void setStoredValueFunding(StoredValueSettlementFundingService funding) { this.storedValueFunding = funding; }

    @Autowired
    void setRecoveries(FundRecoveryService recoveries) { this.recoveries = recoveries; }

    record Participant(long userId, long subjectId, String tier, int rateBps, long performance) { }
    record Allocation(Participant participant, long amount) { }
    record OrderNet(long orderId, Long ownerUserId, long paid, long platform, String channel) { }
    record ChannelAmounts(long wx, long yeepay, long other) { }

    static ChannelAmounts channelAmounts(long amount, long wxBase,long ypBase,long otherBase) {
        long total=wxBase+ypBase+otherBase;
        if (amount==0 || total==0) return new ChannelAmounts(0,0,amount);
        long[] weights={wxBase,ypBase,otherBase}, shares=new long[3];
        BigInteger[] remainders=new BigInteger[3];
        long assigned=0;
        for (int i=0;i<3;i++) {
            BigInteger[] division=BigInteger.valueOf(amount).multiply(BigInteger.valueOf(weights[i])).divideAndRemainder(BigInteger.valueOf(total));
            shares[i]=division[0].longValueExact(); remainders[i]=division[1]; assigned+=shares[i];
        }
        Integer[] indices={0,1,2};
        Arrays.sort(indices,Comparator.<Integer,BigInteger>comparing(i->remainders[i]).reversed().thenComparingInt(i->i));
        for(int i=0;i<amount-assigned;i++) shares[indices[i]]++;
        return new ChannelAmounts(shares[0],shares[1],shares[2]);
    }

    static Map<Long,ChannelAmounts> allocateChannels(Map<Long,Long> targets,long wxBase,long ypBase,long otherBase) {
        long total=targets.values().stream().mapToLong(Long::longValue).sum();
        long attributable=Math.min(total,wxBase+ypBase+otherBase);
        ChannelAmounts totalChannels=channelAmounts(attributable,wxBase,ypBase,otherBase);
        ChannelAmounts remaining=new ChannelAmounts(totalChannels.wx(),totalChannels.yeepay(),totalChannels.other()+total-attributable);
        Map<Long,ChannelAmounts> result=new HashMap<>();
        for(long userId:new TreeSet<>(targets.keySet())) {
            ChannelAmounts shares=channelAmounts(targets.get(userId),remaining.wx(),remaining.yeepay(),remaining.other());
            result.put(userId,shares);
            remaining=new ChannelAmounts(remaining.wx()-shares.wx(),remaining.yeepay()-shares.yeepay(),remaining.other()-shares.other());
        }
        return result;
    }

    static List<Allocation> allocate(long base, List<Participant> participants) {
        Map<String, List<Participant>> byTier = new TreeMap<>();
        for (Participant p : participants) {
            if (p.rateBps() > 0 && p.performance() > 0) byTier.computeIfAbsent(p.tier(), key -> new ArrayList<>()).add(p);
        }
        List<Allocation> result = new ArrayList<>();
        for (List<Participant> tier : byTier.values()) {
            long pool = MallPromotionMath.floorRatio(base, tier.get(0).rateBps(), 10000);
            long total = tier.stream().mapToLong(Participant::performance).sum();
            Map<Long, Long> amounts = new HashMap<>();
            Map<Long, BigInteger> remainders = new HashMap<>();
            long assigned = 0;
            for (Participant p : tier) {
                BigInteger[] divided = BigInteger.valueOf(pool).multiply(BigInteger.valueOf(p.performance()))
                        .divideAndRemainder(BigInteger.valueOf(total));
                long amount = divided[0].longValueExact();
                amounts.put(p.userId(), amount);
                remainders.put(p.userId(), divided[1]);
                assigned += amount;
            }
            tier.sort(Comparator.<Participant, BigInteger>comparing(p -> remainders.get(p.userId())).reversed()
                    .thenComparingLong(Participant::userId));
            for (int i = 0; i < pool - assigned; i++) amounts.merge(tier.get(i).userId(), 1L, Long::sum);
            for (Participant p : tier) result.add(new Allocation(p, amounts.get(p.userId())));
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void settleDay(LocalDate date) {
        Long platformId = jdbc.queryForObject("select id from biz_subject where subject_type='PLATFORM' and deleted=0 order by id limit 1", Long.class);
        if (platformId == null) throw new IllegalStateException("平台资金主体不存在");
        if (recoveries!=null) {
            // 与日分红、储值资金划转申请保持一致：平台账户预算锁先于日批、个人账户锁。
            ledger.ensureAccount(platformId);
            if (jdbc.queryForList("select subject_id from subject_account where subject_id=? and deleted=0 for update",Long.class,platformId).isEmpty()) {
                throw new IllegalStateException("平台资金账户不存在");
            }
        }
        Map<String, Object> config = identities.dividendRulesAt(date);
        jdbc.update("insert ignore into promotion_dividend_batch(stat_date,status,rule_version,platform_min_bps) values(?,'PENDING',?,?)",
                date, config.get("ruleVersion"), config.get("platformMinBps"));
        // 锁定同一自然日后再读取订单、退款、明细及金额。RC 下等待前一事务的最新已提交结果。
        Map<String, Object> batch = jdbc.queryForMap("select * from promotion_dividend_batch where stat_date=? for update", date);
        long batchId = number(batch, "id");
        long revision = number(batch, "target_revision") + 1;
        jdbc.update("update promotion_dividend_batch set next_settle_at=? where id=?", LocalDateTime.now().plusMinutes(10), batchId);
        // 当天未完成分账的订单必须等待，避免先耗尽当日资格或少计平台净额。
        Long pending = jdbc.queryForObject("select count(*) from orders o left join split_snapshot s on s.order_id=o.id and s.deleted=0 and s.promotion_completed_date=? "
                        + "where o.order_type='MALL' and o.promotion_rule_version is not null and o.deleted=0 "
                        + "and o.complete_time>=? and o.complete_time<? and s.id is null",
                Long.class,date,date.atStartOfDay(), date.plusDays(1).atStartOfDay());
        if (pending != null && pending > 0) {
            jdbc.update("update promotion_dividend_batch set status='ADJUSTMENT_PENDING' where stat_date=? and status='SETTLED'",date);
            return;
        }
        // 退款资金冲正失败时暂缓该日统计，待原资金异常处理后统一结算。
        Long pendingRefund = jdbc.queryForObject("select count(*) from refund r join split_snapshot s on s.order_id=r.order_id join orders o on o.id=r.order_id "
                        + "left join promotion_refund_posting p on CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)) where s.promotion_completed_date=? "
                        + "and r.status='SUCCESS' and r.deleted=0 and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) "
                        + "or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) and p.refund_no is null", Long.class, date);
        Long conflict=jdbc.queryForObject("select count(*) from refund_dispatch_history h join orders o on CAST(o.order_no AS BINARY(256))=CAST(h.order_no AS BINARY(256)) join split_snapshot s on s.order_id=o.id where h.review_status='CONFLICT' and s.deleted=0 and s.promotion_completed_date=?",Long.class,date);
        Long paymentReview=jdbc.queryForObject("select count(*) from balance_pay_intent i join orders o on o.order_no=i.order_no join split_snapshot s on s.order_id=o.id where i.status='REVIEW' and i.deleted=0 and s.deleted=0 and s.promotion_completed_date=?",Long.class,date);
        if (pendingRefund != null && pendingRefund > 0 || conflict!=null && conflict>0L || paymentReview!=null && paymentReview>0L) {
            jdbc.update("update promotion_dividend_batch set status='ADJUSTMENT_PENDING' where stat_date=? and status='SETTLED'", date);
            return;
        }
        List<OrderNet> orders = jdbc.query("select s.order_id,s.promotion_owner_user_id,coalesce(sum(case when r.status<>'CANCELED' then r.amount else 0 end),0) as paid, "
                        + "coalesce(sum(case when r.subject_id=? and r.status<>'CANCELED' then r.amount else 0 end),0) as platform, max(r.fund_channel) as fund_channel "
                        + "from split_snapshot s left join settlement_record r on r.order_id=s.order_id and r.deleted=0 "
                        + "where s.promotion_completed_date=? and s.deleted=0 group by s.id,s.order_id,s.promotion_owner_user_id",
                (rs, row) -> new OrderNet(rs.getLong(1),rs.getObject(2, Long.class), rs.getLong(3), rs.getLong(4),rs.getString(5)), platformId, date);
        long paid = orders.stream().mapToLong(OrderNet::paid).sum();
        long platform = orders.stream().mapToLong(OrderNet::platform).sum();
        Map<Long, Long> performance = new HashMap<>();
        for (OrderNet o : orders) if (o.ownerUserId() != null && o.paid() > 0) performance.merge(o.ownerUserId(), o.paid(), Long::sum);

        long base = Math.max(0L, platform - MallPromotionMath.minimumRetention(paid, (int) number(batch, "platform_min_bps")));
        Map<String,long[]> channelNets=new HashMap<>();
        for (OrderNet o:orders) {
            if ("STORED_VALUE".equals(o.channel()) && storedValueFunding != null) {
                List<StoredValueSettlementFundingService.ChannelNet> source = storedValueFunding.confirmedOrderNet(o.orderId());
                long sourcePaid = source.stream().mapToLong(StoredValueSettlementFundingService.ChannelNet::paid).sum();
                long sourcePlatform = source.stream().mapToLong(StoredValueSettlementFundingService.ChannelNet::platform).sum();
                if (sourcePaid == o.paid() && sourcePlatform == o.platform()) {
                    for (var value : source) addNet(channelNets, value.channel(), value.paid(), value.platform());
                    continue;
                }
            }
            addNet(channelNets, o.channel(),o.paid(),o.platform());
        }
        int minBps=(int)number(batch,"platform_min_bps");
        long wxBase=channelBase(channelNets.get("WX"),minBps),ypBase=channelBase(channelNets.get("YP"),minBps),otherBase=channelBase(channelNets.get("OTHER"),minBps);
        boolean initial = "PENDING".equals(batch.get("status"));
        List<Participant> participants = new ArrayList<>();
        List<Map<String, Object>> details = jdbc.queryForList("select * from promotion_dividend_detail where batch_id=? order by user_id for update", batchId);
        if (initial) {
            for (long userId : new TreeSet<>(performance.keySet())) {
                Map<String, Object> tier = identities.dividendTierAt(userId,date);
                if (tier.get("subjectId") == null || number(tier, "dividendRateBps") <= 0) continue;
                participants.add(new Participant(userId, number(tier, "subjectId"), String.valueOf(tier.get("dividendTier")),
                        (int) number(tier, "dividendRateBps"), performance.get(userId)));
            }
        } else {
            // 跨日退款使用原日身份快照，不能用现在升级后的身份重新分配。
            for (Map<String, Object> d : details) {
                long userId = number(d, "user_id");
                participants.add(new Participant(userId, number(d, "subject_id"), String.valueOf(d.get("tier")),
                        (int) number(d, "rate_bps"), performance.getOrDefault(userId, 0L)));
            }
        }
        Map<Long, Long> targets = new HashMap<>();
        for (Allocation a : allocate(base, participants)) targets.put(a.participant().userId(), a.amount());
        long totalAmount = targets.values().stream().mapToLong(Long::longValue).sum();
        if (totalAmount > base) throw new IllegalStateException("日分红超过可分配资金");
        Map<Long,ChannelAmounts> channelsByUser=allocateChannels(targets,wxBase,ypBase,otherBase);
        String bizNo = "DIVIDEND:" + date;
        boolean changed = initial;
        if (initial) {
            if (recoveries == null && totalAmount > 0) post(platformId, -totalAmount, bizNo, "每日分红独立计提", false);
            for (Participant p : participants) {
                long amount = targets.getOrDefault(p.userId(), 0L);
                ChannelAmounts channels=channelsByUser.getOrDefault(p.userId(),new ChannelAmounts(0,0,0));
                jdbc.update("insert into promotion_dividend_detail(batch_id,user_id,subject_id,tier,rate_bps,performance,amount,wx_amount,yeepay_amount,other_amount,pending_credit_fen) values(?,?,?,?,?,?,?,?,?,?,?)",
                        batchId, p.userId(), p.subjectId(), p.tier(), p.rateBps(), p.performance(), amount,channels.wx(),channels.yeepay(),channels.other(),recoveries == null ? 0L : amount);
                if (recoveries == null && amount > 0) post(p.subjectId(), amount, bizNo, "每日分红", true);
            }
        } else {
            long deltaTotal = totalAmount - number(batch, "total_amount");
            List<Map<String, Object>> changes = new ArrayList<>();
            for (Map<String, Object> d : details) {
                long detailId = number(d, "id"), userId = number(d, "user_id");
                List<Map<String, Object>> previous = jdbc.queryForList("select performance,amount,wx_amount,yeepay_amount,other_amount from promotion_dividend_adjustment where detail_id=? order by id desc limit 1", detailId);
                Map<String, Object> old = previous.isEmpty() ? d : previous.get(0);
                long oldAmount = number(old, "amount"), oldPerformance = number(old, "performance");
                long amount = targets.getOrDefault(userId, 0L), newPerformance = performance.getOrDefault(userId, 0L);
                ChannelAmounts channels=channelsByUser.getOrDefault(userId,new ChannelAmounts(0,0,0));
                if (amount == oldAmount && newPerformance == oldPerformance && channels.wx()==number(old,"wx_amount")
                        && channels.yeepay()==number(old,"yeepay_amount") && channels.other()==number(old,"other_amount")) continue;
                long delta = amount - oldAmount;
                changed = true;
                jdbc.update("insert into promotion_dividend_adjustment(batch_id,detail_id,previous_performance,performance,previous_amount,amount,change_amount,wx_amount,yeepay_amount,other_amount,target_revision) values(?,?,?,?,?,?,?,?,?,?,?)",
                        batchId, detailId, oldPerformance, newPerformance, oldAmount, amount, delta,channels.wx(),channels.yeepay(),channels.other(),revision);
                jdbc.update("update promotion_dividend_detail set fund_next_retry_at=current_timestamp where id=?", detailId);
                changes.add(Map.of("subject", number(d, "subject_id"), "detail",detailId, "pending",number(d,"pending_credit_fen"), "delta", delta));
            }
            if (recoveries == null) {
                // 兼容旧构造器下的纯规则测试，实际 Spring 服务使用追偿服务。
                for (Map<String, Object> c : changes) if (number(c, "delta") < 0) post(number(c, "subject"), number(c, "delta"), bizNo, "日分红退款冲正", false);
                if (deltaTotal != 0) post(platformId, -deltaTotal, bizNo, "日分红计提差额调整", false);
                for (Map<String, Object> c : changes) if (number(c, "delta") > 0) post(number(c, "subject"), number(c, "delta"), bizNo, "日分红补发", true);
            } else {
                long recovered = 0;
                for (Map<String,Object> c: changes) {
                    long delta=number(c,"delta"), detailId=number(c,"detail"), pendingCredit=number(c,"pending");
                    if (delta < 0) {
                        // 未入个人本地账的补发先撤销；只有实际已经入账的部分形成回收义务。
                        long cancelPending=Math.min(-delta,pendingCredit);
                        pendingCredit-=cancelPending;
                        long due=-delta-cancelPending;
                        if (due>0) recovered=Math.addExact(recovered,recoveries.recoverDividend(
                                bizNo+":"+detailId+":"+revision,bizNo,number(c,"subject"),due));
                    } else if (delta>0) pendingCredit=Math.addExact(pendingCredit,delta);
                    jdbc.update("update promotion_dividend_detail set pending_credit_fen=? where id=?",pendingCredit,detailId);
                }
                if (recovered>0) post(platformId,recovered,bizNo,"日分红实际回收",false);
            }
        }
        if (recoveries != null) postAvailableCredits(batchId,platformId,bizNo);
        if (changed || !"SETTLED".equals(batch.get("status")) || paid != number(batch, "paid_amount") || platform != number(batch, "platform_amount") || totalAmount != number(batch, "total_amount")) {
            jdbc.update("update promotion_dividend_batch set paid_amount=?,platform_amount=?,base_amount=?,total_amount=?,target_revision=?,status='SETTLED' where id=?",
                    paid, platform, base, totalAmount, revision, batchId);
        }
        jdbc.update("update promotion_dividend_batch set next_settle_at=? where id=?", LocalDateTime.now().plusMinutes(30),batchId);
    }

    private void postAvailableCredits(long batchId,long platformId,String bizNo) {
        if (recoveries.hasOpenRecovery(platformId)) return;
        List<Map<String,Object>> pending=jdbc.queryForList("select id,subject_id,pending_credit_fen from promotion_dividend_detail where batch_id=? and pending_credit_fen>0 order by id for update",batchId);
        if (pending.isEmpty()) return;
        ledger.ensureAccount(platformId);
        Long available=jdbc.queryForObject("select available_balance from subject_account where subject_id=? and deleted=0 for update",Long.class,platformId);
        long remaining=Math.max(0L,available==null?0L:available);
        for (Map<String,Object> row:pending) {
            long expected=number(row,"pending_credit_fen"), amount=Math.min(expected,remaining);
            if (amount<=0) break;
            post(platformId,-amount,bizNo,"日分红实际资金计提",false);
            post(number(row,"subject_id"),amount,bizNo,"日分红权益入账",true);
            jdbc.update("update promotion_dividend_detail set pending_credit_fen=?,fund_next_retry_at=current_timestamp where id=?",expected-amount,number(row,"id"));
            remaining-=amount;
        }
    }

    private long channelBase(long[] net,int minBps) {
        return net==null?0:Math.max(0,net[1]-MallPromotionMath.minimumRetention(net[0],minBps));
    }

    private void addNet(Map<String,long[]> channelNets, String channel, long paid, long platform) {
        String key="WXPAY".equals(channel)?"WX":"YEEPAY".equals(channel)?"YP":"OTHER";
        long[] net=channelNets.computeIfAbsent(key,k->new long[2]);
        net[0]+=paid;
        net[1]+=platform;
    }

    private void post(long subjectId, long delta, String bizNo, String remark, boolean income) {
        ledger.post(new LedgerService.Posting(subjectId, null, income ? "INCOME" : "ADJUST", delta,
                LedgerService.BUCKET_AVAILABLE, null, null, null, "PROMOTION_DIVIDEND", bizNo,
                LedgerService.SETTLE_SETTLED, remark));
    }

    static long number(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? 0L : ((Number) value).longValue();
    }
}
