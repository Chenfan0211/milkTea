package com.wuling.trade.pay.giftcard;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.common.alert.AlertChannel;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.service.PaymentGateway;
import com.wuling.trade.service.PaymentGatewayResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Objects;

/** 礼品卡退款按原收款通道执行，营销域维护退款和礼品卡状态。 */
@Service
public class GiftCardRefundService {

    private static final Logger log = LoggerFactory.getLogger(GiftCardRefundService.class);
    private static final List<String> PAID_STATUSES = List.of("PAID", "REFUNDING", "REFUNDED");

    private final GiftCardOrderPort orderPort;
    private final PaymentGatewayResolver gatewayResolver;
    private final PaymentMapper paymentMapper;
    private final AlertChannel alertChannel;
    private final TransactionTemplate transactions;
    private long afterId;

    public GiftCardRefundService(GiftCardOrderPort orderPort,
                                 PaymentGatewayResolver gatewayResolver,
                                 PaymentMapper paymentMapper,
                                 AlertChannel alertChannel,
                                 PlatformTransactionManager manager) {
        this.orderPort = orderPort;
        this.gatewayResolver = gatewayResolver;
        this.paymentMapper = paymentMapper;
        this.alertChannel = alertChannel;
        this.transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private record Submission(Payment payment, PaymentGateway gateway, GiftCardRefundResult refund) {}

    /** 原退款号及本地退款状态先持久化，再发起渠道退款；超时只查原号。 */
    public GiftCardRefundResult refund(String orderNo, Long userId, String reason) {
        if (!StringUtils.hasText(orderNo)) throw bad("订单号不能为空");
        Submission submission = transactions.execute(status -> prepare(orderNo, userId, reason));
        GiftCardRefundResult refund = submission.refund();
        Payment payment = submission.payment();
        if ("MOCK".equalsIgnoreCase(payment.getChannel())) {
            finishRejectedOrMock(orderNo, refund.refundNo(), true, null);
            return new GiftCardRefundResult(refund.refundNo(), refund.amount(), "SUCCESS");
        }

        PaymentGateway.RefundApplyResult result;
        try {
            // 礼品卡直接结算平台，整单原路退款，不传经营方分账归集明细。
            result = submission.gateway().refund(orderNo, refund.refundNo(), refund.amount(), reason);
        } catch (RuntimeException e) {
            log.warn("礼品卡退款受理结果未知 orderNo={} refundNo={}", orderNo, refund.refundNo());
            throw unknown(orderNo, refund.refundNo());
        }
        if (result == null || result.unknown()) throw unknown(orderNo, refund.refundNo());
        if (!result.accepted()) {
            String reasonText = StringUtils.hasText(result.failReason()) ? result.failReason() : "支付通道未受理退款";
            if ("YEEPAY".equalsIgnoreCase(payment.getChannel())) {
                // 易宝同步拒绝不能释放原退款号，待原号查单证明最终失败后方可恢复。
                log.warn("易宝礼品卡退款受理拒绝，保留原号待核证 orderNo={} refundNo={}", orderNo, refund.refundNo());
                throw unknown(orderNo, refund.refundNo());
            }
            finishRejectedOrMock(orderNo, refund.refundNo(), false, reasonText);
            throw new BusinessException(ResultCode.ERROR, "退款发起失败：" + reasonText);
        }
        return refund;
    }

    private Submission prepare(String orderNo, Long userId, String reason) {
        GiftCardOrderPort.GiftCardOrderView order = requireOrder(orderNo);
        if (userId == null || !userId.equals(order.getUserId()))
            throw new BusinessException(ResultCode.FORBIDDEN, "无权操作该礼品卡订单");
        Payment payment = requirePayment(order);
        // 与通知及定时查单使用同一支付行锁，防止旧退款失败将新退款恢复为可用。
        order = requireOrder(orderNo);
        if (!"PAID".equals(order.getPayStatus()) || !"PAID".equals(order.getStatus())
                || !"UNVERIFIED".equals(order.getVerifyStatus()) || !"PAID".equals(payment.getStandardStatus()))
            throw bad("当前订单状态不可退款");
        checkPaymentIdentity(payment, order);
        PaymentGateway gateway = originalGateway(payment);
        GiftCardRefundResult refund = orderPort.refundBegin(orderNo, reason);
        if (refund == null || !isRefund(refund.refundNo()) || !payment.getAmount().equals(refund.amount())
                || !"REFUNDING".equals(refund.status())) throw bad("礼品卡退款受理信息与原支付不一致");
        updatePaymentStatus(payment, "REFUNDING", "REFUNDING");
        return new Submission(payment, gateway, refund);
    }

    /** 微信原有回调入口；与易宝一样，通知仅用于唤醒渠道查证。 */
    public void onRefundResult(String orderNo, String refundNo, boolean success,
                               String wxRefundId, String failReason) {
        reconcileRefundNotification(orderNo, refundNo, "WXPAY", success ? wxRefundId : null);
    }

    public void reconcileRefundNotification(String orderNo, String refundNo, String channel, String providerRefundNo) {
        if (!StringUtils.hasText(orderNo) || !orderNo.startsWith("GC") || !isRefund(refundNo))
            throw bad("退款回调缺少匹配的礼品卡订单号或退款单号");
        transactions.executeWithoutResult(status -> reconcile(orderNo, refundNo, channel, providerRefundNo, true));
    }

    /** 营销域原退款记录是恢复依据；扫描只会查单，不会再次发送退款。 */
    @Scheduled(cron = "${app.gift-card.refund-reconcile-cron:35 */1 * * * ?}")
    public synchronized void reconcileRefunds() {
        try {
            var refunds = orderPort.refundsToReconcile(afterId);
            if (refunds.isEmpty()) {
                afterId = 0;
                return;
            }
            for (var refund : refunds) {
                afterId = refund.id();
                try {
                    transactions.executeWithoutResult(status -> reconcile(refund.orderNo(), refund.refundNo(), null, null, false));
                } catch (RuntimeException e) {
                    log.warn("礼品卡退款原号待核证 refundNo={}", refund.refundNo());
                }
            }
        } catch (RuntimeException e) {
            log.warn("礼品卡退款扫描暂不可用");
        }
    }

    private void reconcile(String orderNo, String refundNo, String notificationChannel, String providerRefundNo, boolean notified) {
        GiftCardOrderPort.GiftCardOrderView order = requireOrder(orderNo);
        Payment payment = requirePayment(order);
        order = requireOrder(orderNo);
        checkPaymentIdentity(payment, order);
        if (notified && (notificationChannel == null || !notificationChannel.equalsIgnoreCase(payment.getChannel()))) throw bad("退款通知与原支付渠道不一致");
        var refund = requireRefund(payment, refundNo);
        if ("SUCCESS".equals(refund.status()) && "REFUNDED".equals(payment.getStandardStatus())) return;
        if (!notified && "FAILED".equals(refund.status()) && !"REFUNDING".equals(payment.getStandardStatus())) return;
        if (!notified && !refund.latest() && !"REFUNDING".equals(refund.status())) return;

        PaymentGateway gateway = originalGateway(payment);
        if ("MOCK".equalsIgnoreCase(payment.getChannel())) return;
        String verified = gateway.queryRefundVerifiedAmounts(orderNo, refundNo, refund.amount(), payment.getAmount());
        if ("SUCCESS".equalsIgnoreCase(verified)) {
            if (!refund.latest() || ("REFUNDED".equals(payment.getStandardStatus()) && !"SUCCESS".equals(refund.status()))) {
                alertChannel.send(AlertChannel.Level.CRITICAL, "礼品卡退款原号终态冲突", "原退款成功且存在另一退款记录，需对账核查。refundNo=" + refundNo, orderNo);
            }
            if (!"SUCCESS".equals(refund.status())) orderPort.refundConfirm(orderNo, refundNo, providerRefundNo);
            updatePaymentStatus(payment, "REFUNDED", "REFUND");
        } else if (List.of("FAIL", "FAILED", "CLOSED").stream().anyMatch(state -> state.equalsIgnoreCase(verified))) {
            // ABNORMAL、未知及未找到均不能证明原退款已最终失败。
            if (!refund.latest() || "SUCCESS".equals(refund.status()) || "REFUNDED".equals(payment.getStandardStatus())) return;
            if (!"FAILED".equals(refund.status())) orderPort.refundFail(orderNo, refundNo, "原渠道退款终态：" + verified);
            updatePaymentStatus(payment, "PAID", "SUCCESS");
        }
    }

    private void finishRejectedOrMock(String orderNo, String refundNo, boolean success, String reason) {
        transactions.executeWithoutResult(status -> {
            Payment payment = requirePayment(requireOrder(orderNo));
            var refund = requireRefund(payment, refundNo);
            if (!refund.latest() || !"REFUNDING".equals(refund.status()) || !"REFUNDING".equals(payment.getStandardStatus())) return;
            if (success) orderPort.refundConfirm(orderNo, refundNo, null);
            else orderPort.refundFail(orderNo, refundNo, reason);
            updatePaymentStatus(payment, success ? "REFUNDED" : "PAID", success ? "REFUND" : "SUCCESS");
        });
    }

    private GiftCardOrderPort.RefundView requireRefund(Payment payment, String refundNo) {
        var refund = orderPort.findRefund(payment.getOrderNo(), refundNo);
        if (refund == null || !payment.getOrderNo().equals(refund.orderNo()) || !refundNo.equals(refund.refundNo())
                || !payment.getAmount().equals(refund.amount()) || !List.of("REFUNDING", "FAILED", "SUCCESS").contains(refund.status()))
            throw bad("礼品卡退款号、金额或原订单证据不一致");
        return refund;
    }

    private GiftCardOrderPort.GiftCardOrderView requireOrder(String orderNo) {
        var order = orderPort.findByOrderNo(orderNo);
        if (order == null) throw new BusinessException(ResultCode.NOT_FOUND, "礼品卡订单不存在");
        if (!orderNo.equals(order.getOrderNo()) || order.getAmount() == null || order.getAmount() <= 0
                || !StringUtils.hasText(order.getTransactionId()) || order.getTransactionId().startsWith("DEMO-"))
            throw bad("礼品卡原订单金额或真实支付流水未核证");
        return order;
    }

    private Payment requirePayment(GiftCardOrderPort.GiftCardOrderView order) {
        List<Payment> rows = paymentMapper.selectList(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getBizType, Payment.BIZ_GIFT_CARD).eq(Payment::getOrderNo, order.getOrderNo())
                .in(Payment::getStandardStatus, PAID_STATUSES).last("limit 2 for update"));
        if (rows.size() != 1 || rows.get(0).getId() == null) throw bad("缺少唯一礼品卡原支付记录，请转人工处理");
        Payment payment = rows.get(0);
        checkPaymentIdentity(payment, order);
        return payment;
    }

    private void checkPaymentIdentity(Payment payment, GiftCardOrderPort.GiftCardOrderView order) {
        if (!Payment.BIZ_GIFT_CARD.equals(payment.getBizType()) || !order.getOrderNo().equals(payment.getOrderNo())
                || !Objects.equals(payment.getAmount(), order.getAmount()) || !order.getTransactionId().equals(payment.getTransactionId())
                || !PAID_STATUSES.contains(payment.getStandardStatus()))
            throw bad("礼品卡支付记录与原订单不一致，请转人工处理");
    }

    private PaymentGateway originalGateway(Payment payment) {
        String channel = payment.getChannel();
        if (channel == null || !List.of("WXPAY", "YEEPAY", "MOCK").contains(channel)) throw bad("礼品卡原支付渠道待核证");
        PaymentGateway gateway;
        try {
            gateway = gatewayResolver.forPayment(payment);
        } catch (IllegalStateException e) {
            throw bad("礼品卡原支付通道或商户不一致，请转人工核查");
        }
        if (gateway == null || !channel.equalsIgnoreCase(gateway.channel())) throw bad("礼品卡原支付渠道不可用");
        if ("MOCK".equals(channel)) {
            if (!gatewayResolver.isMockChannel()) throw bad("历史模拟支付订单请转人工退款");
            return gateway;
        }
        String merchant = gateway.fundMerchantNo();
        if (!StringUtils.hasText(merchant)) throw bad("礼品卡原收款商户待核证");
        if (StringUtils.hasText(payment.getFundMerchantNo())) {
            if (!merchant.equals(payment.getFundMerchantNo())) throw bad("礼品卡原收款商户不一致");
        } else {
            // 老微信订单没有持久化商编；必须由原真实查单证据确认，绝不能猜测当前商编。
            if (!"WXPAY".equals(channel)) throw bad("礼品卡原收款商户未记录，请转人工核对");
            var original = gateway.queryOrder(payment.getOrderNo());
            if (original == null || !payment.getOrderNo().equals(original.outTradeNo()) || !merchant.equals(original.mchId())
                    || !payment.getTransactionId().equals(original.transactionId()) || !payment.getAmount().equals(original.totalAmount())
                    || !"CNY".equals(original.currency()) || !("SUCCESS".equals(original.tradeState()) || "REFUND".equals(original.tradeState())))
                throw bad("历史礼品卡原支付商编未核证，请转人工处理");
            Payment patch = new Payment();
            patch.setFundMerchantNo(merchant);
            if (paymentMapper.update(patch, new LambdaQueryWrapper<Payment>().eq(Payment::getId, payment.getId())
                    .and(w -> w.isNull(Payment::getFundMerchantNo).or().eq(Payment::getFundMerchantNo, ""))) != 1)
                throw bad("礼品卡原商户证据保存失败，请稍后重试");
            payment.setFundMerchantNo(merchant);
        }
        return gateway;
    }

    private void updatePaymentStatus(Payment payment, String standardStatus, String thirdStatus) {
        if (standardStatus.equals(payment.getStandardStatus())) return;
        if ("REFUNDED".equals(payment.getStandardStatus()) || ("PAID".equals(standardStatus) && !"REFUNDING".equals(payment.getStandardStatus()))) return;
        Payment patch = new Payment();
        patch.setStandardStatus(standardStatus);
        patch.setThirdStatus(thirdStatus);
        if (paymentMapper.update(patch, new LambdaQueryWrapper<Payment>().eq(Payment::getId, payment.getId())
                .eq(Payment::getStandardStatus, payment.getStandardStatus())) != 1)
            throw new BusinessException(ResultCode.ERROR, "礼品卡支付状态同步待核对");
        payment.setStandardStatus(standardStatus);
        payment.setThirdStatus(thirdStatus);
    }

    private BusinessException unknown(String orderNo, String refundNo) {
        alertChannel.send(AlertChannel.Level.CRITICAL, "礼品卡退款受理结果未知", "原退款号保持退款中，待渠道核证。refundNo=" + refundNo, orderNo);
        return new BusinessException(ResultCode.ERROR, "退款受理结果未知，请稍后查询订单状态再重试");
    }

    static boolean isRefund(String refundNo) { return refundNo != null && refundNo.startsWith("GR"); }

    private BusinessException bad(String message) { return new BusinessException(ResultCode.BAD_REQUEST, message); }
}
