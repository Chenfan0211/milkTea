package com.wuling.trade.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.trade.entity.BalancePayIntent;
import com.wuling.trade.entity.Order;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.BalancePayIntentMapper;
import com.wuling.trade.mapper.OrderMapper;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.pay.storedvalue.StoredValueBalancePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 余额支付「扣款-落库」补偿对账任务。
 *
 * <p><b>它解决什么</b>：余额支付在 trade 域一次事务里
 * 「调 marketing 扣余额 → 置订单已支付 → 写支付单」。扣余额发生在 marketing 库
 * （远程、独立事务、立即提交），订单落库在 trade 库。若 trade 本地事务在
 * 扣款成功后回滚，就会留下「已扣款但订单未支付」的悬挂单 —— 用户钱被扣了，
 * 订单却还是待支付，且无支付记录。
 *
 * <p><b>判定与处理（只处理资金，不改订单状态）</b>：
 * <ol>
 *   <li>扫 {@code balance_pay_intent} 中状态为 PENDING 的记录；</li>
 *   <li>若订单已支付、发货、完成或退款且有 PAID 支付单 → 标记 DONE（正常，补漏）；</li>
 *   <li>否则（订单仍未支付，或支付单缺失）→ 视为悬挂单，调用 marketing
 *       退回余额，并把意图标记 COMPENSATED。</li>
 * </ol>
 *
 * <p><b>为什么只退回余额、不自动把订单置为已支付</b>：资金与订单状态一旦错位，
 * 保守做法是「退钱」而不是「猜订单该不该付」—— 把钱退回用户，让用户重新支付，
 * 风险远低于「凭空把一笔未确认的扣款当成已支付交付商品」。
 *
 * <p><b>幂等与并发</b>：每笔独立事务先锁订单，与正常支付串行；
 * marketing 以 COMP 业务号保证重放只退一次，本地按 PENDING 条件更新。
 * 频率可用 {@code app.balance-pay-reconcile.cron} 覆盖，默认每 5 分钟一次
 * （悬挂单窗口应尽量短）。
 */
@Component
public class BalancePayReconcileJob {

    private static final Logger log = LoggerFactory.getLogger(BalancePayReconcileJob.class);

    private final BalancePayIntentMapper intentMapper;
    private final OrderMapper orderMapper;
    private final PaymentMapper paymentMapper;
    private final StoredValueBalancePort storedValueBalancePort;
    private final boolean enabled;
    private final TransactionTemplate transactions;
    private long afterId;

    public BalancePayReconcileJob(BalancePayIntentMapper intentMapper,
                                  OrderMapper orderMapper,
                                  PaymentMapper paymentMapper,
                                  StoredValueBalancePort storedValueBalancePort,
                                  boolean enabled) {
        this(intentMapper, orderMapper, paymentMapper, storedValueBalancePort, enabled, null);
    }

    @Autowired
    public BalancePayReconcileJob(BalancePayIntentMapper intentMapper,
                                  OrderMapper orderMapper,
                                  PaymentMapper paymentMapper,
                                  StoredValueBalancePort storedValueBalancePort,
                                  @Value("${app.balance-pay-reconcile.enabled:true}") boolean enabled,
                                  PlatformTransactionManager transactionManager) {
        this.intentMapper = intentMapper;
        this.orderMapper = orderMapper;
        this.paymentMapper = paymentMapper;
        this.storedValueBalancePort = storedValueBalancePort;
        this.enabled = enabled;
        this.transactions = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        if (this.transactions != null) {
            this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        }
    }

    @Scheduled(cron = "${app.balance-pay-reconcile.cron:0 */5 * * * ?}")
    public synchronized void reconcile() {
        if (!enabled) {
            return;
        }
        try {
            List<BalancePayIntent> pendings = intentMapper.selectList(
                    new LambdaQueryWrapper<BalancePayIntent>()
                            .eq(BalancePayIntent::getStatus, BalancePayIntent.STATUS_PENDING)
                            .gt(BalancePayIntent::getId,afterId).orderByAsc(BalancePayIntent::getId).last("limit 200"));
            if(pendings.isEmpty() && afterId!=0){
                afterId=0;
                pendings=intentMapper.selectList(new LambdaQueryWrapper<BalancePayIntent>()
                        .eq(BalancePayIntent::getStatus,BalancePayIntent.STATUS_PENDING).orderByAsc(BalancePayIntent::getId).last("limit 200"));
            }
            if (pendings.isEmpty()) {
                return;
            }
            int done = 0;
            int compensated = 0;
            for (BalancePayIntent intent : pendings) {
                if(intent.getId()!=null)afterId=intent.getId();
                // 只有「较老」的意图才处理：给正常流程留出提交时间，
                // 避免主事务尚未提交就被误判为悬挂单而回冲（那会造成双重扣款）。
                if (intent.getCreateTime() != null
                        && intent.getCreateTime().isAfter(LocalDateTime.now().minusMinutes(2))) {
                    continue;
                }
                try {
                    String outcome = transactions == null ? reconcileOne(intent)
                            : transactions.execute(status -> reconcileOne(intent));
                    if (BalancePayIntent.STATUS_DONE.equals(outcome)) done++;
                    if (BalancePayIntent.STATUS_COMPENSATED.equals(outcome)) compensated++;
                } catch (Exception e) {
                    // 回冲失败保留 PENDING，下轮重试；记日志并告警，不中断整批
                    log.error("余额支付悬挂单回冲失败，保留 PENDING 下轮重试 orderNo={} err={}",
                            intent.getOrderNo(), e.getMessage());
                }
            }
            if (done > 0 || compensated > 0) {
                log.info("余额支付补偿完成 done={} compensated={}", done, compensated);
            }
        } catch (Exception e) {
            // 补偿任务失败不应影响其他定时任务
            log.error("余额支付补偿任务执行失败", e);
        }
    }

    /** 每笔查证与补偿共享正常支付持有的订单行锁。 */
    private String reconcileOne(BalancePayIntent intent) {
        // 与正常支付共享订单行锁；查证、远端退款、意图更新全程持锁至提交。
        Order order = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                .eq(Order::getOrderNo, intent.getOrderNo())
                .last("limit 1 for update"));
        // 循环中拿到的意图可能已经被用户新尝试或另一实例推进；订单锁后重新读取最新意图。
        var current=intentMapper.selectOne(new LambdaQueryWrapper<BalancePayIntent>().eq(BalancePayIntent::getId,intent.getId()).last("for update"));
        if(current==null || !BalancePayIntent.STATUS_PENDING.equals(current.getStatus()))return null;
        if(current.getUserId()==null || current.getAmount()==null || current.getAmount()<=0
                || !intent.getOrderNo().equals(current.getOrderNo())
                || order!=null && (!current.getUserId().equals(order.getUserId()) || !current.getAmount().equals(order.getPaidAmount())))
            return review(current,"原余额支付意图与业务订单身份或金额不匹配");
        long epoch=current.getAttemptEpoch()==null?1L:current.getAttemptEpoch();
        var paid=paymentMapper.selectList(new LambdaQueryWrapper<Payment>().eq(Payment::getOrderNo,current.getOrderNo())
                .in(Payment::getStandardStatus,"PAID","REFUNDING","REFUNDED")
                .and(q->q.eq(Payment::getBizType,Payment.BIZ_ORDER).or().isNull(Payment::getBizType)).last("for update"));
        String outcome;
        boolean paidLifecycle=order!=null && (List.of(OrderService.STATUS_PAID,OrderService.STATUS_SHIPPED,OrderService.STATUS_COMPLETED,OrderService.STATUS_REFUNDED).contains(order.getStatus())
                || OrderService.STATUS_CANCELED.equals(order.getStatus()) && "REFUNDED".equals(order.getRefundStatus()));
        if(paidLifecycle || !paid.isEmpty()){
            if(!paidLifecycle || paid.size()!=1)return review(current,"订单与支付记录不一致，请核实资金事实");
            Payment payment=paid.get(0);
            if(!order.getId().equals(payment.getOrderId()) || !current.getAmount().equals(payment.getAmount())
                    || !PaymentService.isStoredValueChannel(payment.getChannel()) || !PaymentService.isStoredValueChannel(order.getPayChannel()))
                return review(current,"已付款订单缺少唯一匹配的储值支付单");
            if(!storedValueBalancePort.confirmPayAttempt(current.getUserId(),current.getAmount(),"PAY:"+current.getOrderNo(),epoch))
                return review(current,"储值扣款已退回、版本错误或未确认，禁止重复补偿及继续支付");
            outcome=BalancePayIntent.STATUS_DONE;
        }else{
            if(order!=null && !List.of(OrderService.STATUS_CREATED,OrderService.STATUS_CANCELED).contains(order.getStatus()))
                return review(current,"业务订单状态未知");
            // 营销端在同一事务封存旧尝试、确认是否扣款并幂等补偿，不再把普通查询不存在当作未扣款。
            outcome=storedValueBalancePort.compensatePayAttempt(current.getUserId(),current.getAmount(),"PAY:"+current.getOrderNo(),epoch);
            if(!BalancePayIntent.STATUS_COMPENSATED.equals(outcome) && !BalancePayIntent.STATUS_NO_DEBIT.equals(outcome))
                throw new IllegalStateException("余额支付补偿未获得明确结果");
        }
        if(intentMapper.update(updateStatus(current.getId(), outcome),
                new LambdaQueryWrapper<BalancePayIntent>()
                        .eq(BalancePayIntent::getId, current.getId())
                        .eq(BalancePayIntent::getAttemptEpoch,epoch)
                        .eq(BalancePayIntent::getStatus, BalancePayIntent.STATUS_PENDING))!=1)throw new IllegalStateException("余额支付补偿结果未提交");
        return outcome;
    }

    private String review(BalancePayIntent current,String reason){
        BalancePayIntent patch=updateStatus(current.getId(),BalancePayIntent.STATUS_REVIEW);
        patch.setReviewReason(reason);
        if(intentMapper.update(patch,new LambdaQueryWrapper<BalancePayIntent>().eq(BalancePayIntent::getId,current.getId())
                .eq(BalancePayIntent::getStatus,BalancePayIntent.STATUS_PENDING))!=1)throw new IllegalStateException("余额支付核证状态未提交");
        return BalancePayIntent.STATUS_REVIEW;
    }

    private BalancePayIntent updateStatus(Long id, String status) {
        BalancePayIntent patch = new BalancePayIntent();
        patch.setId(id);
        patch.setStatus(status);
        return patch;
    }
}
