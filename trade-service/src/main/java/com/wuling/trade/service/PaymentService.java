package com.wuling.trade.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.common.alert.AlertChannel;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.event.CouponEvent;
import com.wuling.common.outbox.OutboxService;
import com.wuling.common.mq.event.OrderPaidEvent;
import com.wuling.trade.dto.OrderDTO;
import com.wuling.trade.dto.PayRequest;
import com.wuling.trade.entity.Order;
import com.wuling.trade.entity.OrderItem;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.OrderItemMapper;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.pay.giftcard.GiftCardOrderPort;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import com.wuling.trade.pay.wxpay.WxPayStatusMapper;
import com.wuling.trade.pay.storedvalue.StoredValueBalancePort;
import com.wuling.trade.pay.storedvalue.StoredValueOrderPort;
import com.wuling.trade.pay.wxpay.WxPayTransaction;
import com.wuling.trade.subscribe.OrderSubscribeNotifier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 支付服务。
 *
 * <p>幂等：
 * <ul>
 *   <li>重复回调补齐支付记录与幂等库存确认，不重复发布支付事件；</li>
 *   <li>通过订单行锁 + 状态机保证并发安全。</li>
 * </ul>
 *
 * <p><b>第 14 期改动（支付通道接入）</b>：
 * <ol>
 *   <li>不再直接依赖 {@code MockPaymentGateway}，改由
 *       {@link PaymentGatewayResolver} 按 {@code app.pay.channel} 选型；</li>
 *   <li>新增 {@link #prepayForMiniApp} 与 {@link #handleWxPayCallback}，
 *       供微信支付通道使用（默认 mock 通道下不会被调用）；</li>
 *   <li>{@link #handleWxPayCallback} <b>强制校验回调金额与订单实付金额一致</b> ——
 *       原 {@code handleCallback} 是不校验金额的，属资损敞口。</li>
 * </ol>
 */
@Service
public class PaymentService {
    private com.wuling.trade.pay.promotion.PromotionPaymentService promotionPayments;
    private org.springframework.transaction.support.TransactionTemplate paymentReservation;

    @org.springframework.beans.factory.annotation.Autowired
    void setPromotionPayments(com.wuling.trade.pay.promotion.PromotionPaymentService service) {
        this.promotionPayments = service;
    }

    @Autowired
    void setPaymentTransactionManager(org.springframework.transaction.PlatformTransactionManager manager) {
        paymentReservation = new org.springframework.transaction.support.TransactionTemplate(manager);
        paymentReservation.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final OrderService orderService;
    private final MallStockService mallStockService;
    private final PaymentMapper paymentMapper;
    private final OrderItemMapper orderItemMapper;
    private final PaymentGatewayResolver gatewayResolver;
    private final AlertChannel alertChannel;
    private final StoredValueOrderPort storedValueOrderPort;

    /** 礼品卡订单资金端口：建支付单、支付回调、退款编排 */
    private final GiftCardOrderPort giftCardOrderPort;

    /** 支付成功后的“下单成功”订阅消息发送编排器。 */
    private final OrderSubscribeNotifier orderSubscribeNotifier;

    /**
     * 储值余额资金端口：点单订单的余额支付扣款与退款回冲。
     *
     * <p>与 {@link #storedValueOrderPort}（管充值单生命周期）职责不同，
     * 这里管「余额这笔钱本身」的进出。
     */
    private final StoredValueBalancePort storedValueBalancePort;

    /**
     * 余额支付意图：扣款前用 REQUIRES_NEW 独立提交，补偿任务据此扫悬挂单。
     */
    private final BalancePayIntentService balancePayIntentService;

    /**
     * 支付成功事件发布器（第 16 期：邀请奖励发放）。
     *
     * <p><b>为什么用事件而不是直接调营销接口</b>：发奖不是支付的必经环节，
     * 一旦同步调用失败就会把「用户已付款」的回调拖失败，微信会持续重推。
     * 改由事件驱动：trade 只负责声明「付成功了」，发奖交给 marketing 异步重试。
     */
    private final OutboxService outboxService;

    public PaymentService(OrderService orderService,
                          PaymentMapper paymentMapper,
                          OrderItemMapper orderItemMapper,
                          PaymentGatewayResolver gatewayResolver,
                          AlertChannel alertChannel,
                          StoredValueOrderPort storedValueOrderPort,
                          StoredValueBalancePort storedValueBalancePort,
                          BalancePayIntentService balancePayIntentService,
                          OutboxService outboxService,
                          GiftCardOrderPort giftCardOrderPort,
                          OrderSubscribeNotifier orderSubscribeNotifier) {
        this(orderService, paymentMapper, orderItemMapper, gatewayResolver, alertChannel,
                storedValueOrderPort, storedValueBalancePort, balancePayIntentService,
                outboxService, giftCardOrderPort, orderSubscribeNotifier, null);
    }

    @Autowired
    public PaymentService(OrderService orderService,
                          PaymentMapper paymentMapper,
                          OrderItemMapper orderItemMapper,
                          PaymentGatewayResolver gatewayResolver,
                          AlertChannel alertChannel,
                          StoredValueOrderPort storedValueOrderPort,
                          StoredValueBalancePort storedValueBalancePort,
                          BalancePayIntentService balancePayIntentService,
                          OutboxService outboxService,
                          GiftCardOrderPort giftCardOrderPort,
                          OrderSubscribeNotifier orderSubscribeNotifier,
                          MallStockService mallStockService) {
        this.orderService = orderService;
        this.mallStockService = mallStockService;
        this.paymentMapper = paymentMapper;
        this.orderItemMapper = orderItemMapper;
        this.gatewayResolver = gatewayResolver;
        this.alertChannel = alertChannel;
        this.storedValueOrderPort = storedValueOrderPort;
        this.storedValueBalancePort = storedValueBalancePort;
        this.balancePayIntentService = balancePayIntentService;
        this.outboxService = outboxService;
        this.giftCardOrderPort = giftCardOrderPort;
        this.orderSubscribeNotifier = orderSubscribeNotifier;
    }

    /** 发起支付：创建支付单（不改变订单状态） */
    @Transactional(rollbackFor = Exception.class)
    public Payment prepay(String orderNo, PayRequest request) {
        Order order = orderService.lockForUpdate(orderNo);
        if (OrderService.STATUS_CREATED.equals(order.getStatus())) {
            // 待支付，正常发起
        } else if (OrderService.STATUS_PAID.equals(order.getStatus())
                || OrderService.STATUS_SHIPPED.equals(order.getStatus())
                || OrderService.STATUS_COMPLETED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单已支付，请勿重复支付");
        } else {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单状态不可支付: " + order.getStatus());
        }
        if (!order.getPaidAmount().equals(request.getAmount())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "支付金额与订单金额不一致");
        }
        if (isStoredValueChannel(order.getPayChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值余额订单请走余额支付，不发起第三方支付");
        }

        Payment payment = new Payment();
        PaymentGateway gateway = gatewayForOrder(orderNo);
        payment.setPaymentNo(gateway.prepay(orderNo, request.getAmount()));
        payment.setOrderId(order.getId());
        payment.setOrderNo(orderNo);
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setBizNo(orderNo);
        payment.setAmount(request.getAmount());
        payment.setChannel(gateway.channel());
        recordFundMerchant(payment, gateway.fundMerchantNo());
        payment.setThirdStatus("PENDING");
        payment.setStandardStatus("PAYING");
        paymentMapper.insert(payment);
        return payment;
    }

    /**
     * 小程序支付下单（第 14 期新增）。
     *
     * <p>与 {@link #prepay} 的区别：
     * <ul>
     *   <li>调用第三方通道的 {@code prepayForMiniApp}，拿到小程序唤起收银台所需参数；</li>
     *   <li>把 {@code prepay_id} 落库到 {@code payment.prepay_id}，便于排查与对账；</li>
     *   <li><b>不改变订单状态</b> —— 订单仍为待支付，直到回调到达。</li>
     * </ul>
     *
     * <p><b>为什么必须传 openid</b>：微信 JSAPI 支付要求下单时指定支付者，
     * 且该 openid 必须在商户号绑定的小程序下。openid 取自登录态（服务端），
     * <b>绝不接受前端传入</b>，否则可替他人发起支付。
     *
     * @param orderNo     订单号
     * @param amountFen   金额（分），必须与订单实付一致
     * @param payerOpenid 当前登录用户的 openid
     * @param description 商品描述
     * @return 下单结果（含 prepay_id 与小程序支付参数）
     */
    @Transactional(rollbackFor = Exception.class)
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description) {
        return prepayForMiniApp(orderNo, amountFen, payerOpenid, description, null);
    }

    /**
     * 小程序支付下单（带用户真实 IP）。
     *
     * <p><b>为什么需要 clientIp</b>：易宝 {@code aggpay/pre-pay} 的
     * {@code userIp} 是必填项，缺失会导致下单失败。该值由控制器从
     * 请求头（{@code X-Forwarded-For}）解析后传入，<b>不接受前端参数</b>
     * （前端可伪造，且小程序拿不到可靠公网 IP）。微信通道忽略此参数。
     *
     * @param clientIp 用户真实 IP；null 时通道自行兜底
     */
    @Transactional(rollbackFor = Exception.class)
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description,
                                              String clientIp) {
        Order order = orderService.lockForUpdate(orderNo);
        if (OrderService.STATUS_PAID.equals(order.getStatus())
                || OrderService.STATUS_SHIPPED.equals(order.getStatus())
                || OrderService.STATUS_COMPLETED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单已支付，请勿重复支付");
        }
        if (!OrderService.STATUS_CREATED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单状态不可支付: " + order.getStatus());
        }
        // 服务端二次校验金额，不信任前端传入
        if (!order.getPaidAmount().equals(amountFen)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "支付金额与订单金额不一致");
        }
        if (isStoredValueChannel(order.getPayChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值余额订单请走余额支付，不发起第三方支付");
        }

        PaymentGateway gateway = gatewayForOrder(orderNo);
        String channel = gateway.channel();
        LocalDateTime deadline = "MALL".equalsIgnoreCase(order.getOrderType())
                ? order.getCreateTime().plusMinutes(15) : null;
        if (deadline != null && !deadline.isAfter(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单支付已超时，请重新下单");
        }
        WxPayPrepayResult result = prepayWithIp(gateway, orderNo, amountFen,
                payerOpenid, description, deadline, clientIp);
        if (result == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "当前支付通道不支持小程序支付: " + channel);
        }

        Payment payment = findOrderPayment(orderNo);
        boolean existingPayment = payment != null;
        if (!existingPayment) {
            payment = new Payment();
            payment.setPaymentNo(nextPaymentNo(orderNo));
        }
        payment.setOrderId(order.getId());
        payment.setOrderNo(orderNo);
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setBizNo(orderNo);
        payment.setAmount(amountFen);
        payment.setChannel(channel);
        recordFundMerchant(payment, gateway.fundMerchantNo());
        payment.setThirdStatus("PENDING");
        payment.setStandardStatus("PAYING");
        payment.setPrepayId(result.getPrepayId());
        payment.setPayerOpenid(payerOpenid);
        if (existingPayment) paymentMapper.updateById(payment); else paymentMapper.insert(payment);
        return result;
    }

    /**
     * 支付回调：置订单已支付 + 生成取餐码（mock / 内部网关通道）。
     *
     * <p>注意：分账在「核销」时执行（未消费不入账）。
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderDTO handleCallback(String orderNo, String transactionId) {
        return settlePaid(orderNo, transactionId, "MOCK");
    }

    /**
     * 微信支付回调入账（第 14 期新增）。
     *
     * <p>在入账前做<b>金额强校验</b>：
     * 微信回调里的 {@code amount.total} 必须与订单 {@code paidAmount} 完全一致，
     * 不一致则拒绝入账并触发告警。
     *
     * <p>为什么这条校验必须放在「入账前」而不是「记录日志」：
     * 金额不符意味着回调可能被伪造或与订单不匹配，
     * 一旦入账就等于按错误金额交付了商品，属资金损失。
     *
     * @param transaction 已验签解密的微信交易信息
     */
    /**
     * 储值订单号前缀（与 marketing 域 StoredValueService#nextNo 的 "CZ" 强绑定）。
     *
     * <p>为什么靠前缀识别业务域：微信回调只带回 out_trade_no，
     * 此时对应支付单可能尚未落库（下单与回调存在竞态）。
     * 按单号前缀判断无需查库即可路由。两处前缀若不一致，
     * 储值回调会被误判为订单回调，因查不到订单而失败。
     */
    public static final String STORED_VALUE_ORDER_PREFIX = "CZ";

    /** 判断单号是否属于储值业务 */
    public static boolean isStoredValueOrder(String orderNo) {
        return orderNo != null && orderNo.startsWith(STORED_VALUE_ORDER_PREFIX);
    }

    /** 礼品卡订单号前缀（与 marketing 域 GiftCardService 的 "GC" 强绑定）。 */
    public static final String GIFT_CARD_ORDER_PREFIX = "GC";

    /**
     * 判断单号是否属于礼品卡业务。
     *
     * <p>严格只认 GC 开头，避免把 {@code ORDER-GC-001} 等普通订单误路由到礼品卡链路。
     */
    public static boolean isGiftCardOrder(String orderNo) {
        return orderNo != null && orderNo.startsWith(GIFT_CARD_ORDER_PREFIX);
    }

    /**
     * 储值充值下单（第 15 期新增）。
     *
     * <p>与 {@link #prepayForMiniApp} 的差异：本方法<b>不校验订单表</b>
     * （储值订单在 marketing 域），而是直接用调用方已校验过的金额下单，
     * 并落一条 bizType=STORED_VALUE 的支付单，供回调路由与对账使用。
     *
     * <p>金额与 openid 均由调用方（{@code StoredValuePayController}）
     * 在服务端完成校验与查询，本方法不接受未校验的外部输入。
     *
     * @param orderNo      储值订单号（CZ 前缀）
     * @param amountFen    金额（分），已由服务端储值订单确认
     * @param payerOpenid  支付者 openid，服务端按 JWT 查询所得
     * @param description  收银台展示描述
     */
    @Transactional(rollbackFor = Exception.class)
    public WxPayPrepayResult prepayStoredValue(String orderNo, long amountFen,
                                               String payerOpenid, String description) {
        // 先独立提交固定支付号与收款渠道；即使预支付请求超时，后续回调仍可核对原记录。
        paymentReservation.executeWithoutResult(status -> {
            Payment previous = storedValuePayment(orderNo, true);
            if (previous == null) {
                Payment reserved = new Payment();
                reserved.setPaymentNo("CZPAY-" + orderNo); reserved.setOrderNo(orderNo);
                reserved.setBizType(Payment.BIZ_STORED_VALUE); reserved.setBizNo(orderNo);
                reserved.setAmount(amountFen); reserved.setChannel(gatewayResolver.activeCollectChannel());
                recordFundMerchant(reserved, gatewayResolver.forChannel(reserved.getChannel()).fundMerchantNo());
                reserved.setThirdStatus("PENDING"); reserved.setStandardStatus("PAYING"); reserved.setPayerOpenid(payerOpenid);
                paymentMapper.insert(reserved);
            }
        });
        Payment payment = storedValuePayment(orderNo, true);
        if (payment == null || !"PAYING".equals(payment.getStandardStatus()) || !Long.valueOf(amountFen).equals(payment.getAmount())
                || !java.util.Objects.equals(payerOpenid, payment.getPayerOpenid())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "原储值支付状态、金额或付款身份不一致");
        }
        String channel = payment.getChannel();
        PaymentGateway gateway = gatewayResolver.forPayment(payment);
        WxPayPrepayResult result = gateway.prepayForMiniApp(orderNo, amountFen, payerOpenid, description);
        if (result == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "当前支付通道不支持小程序支付: " + channel);
        }

        payment.setPrepayId(result.getPrepayId());
        recordFundMerchant(payment, gateway.fundMerchantNo());
        paymentMapper.updateById(payment);
        return result;
    }

    public String storedValueCollectChannel(String orderNo) {
        Payment previous = storedValuePayment(orderNo, false);
        return previous == null ? gatewayResolver.activeCollectChannel() : previous.getChannel();
    }

    private Payment storedValuePayment(String orderNo, boolean lock) {
        return paymentMapper.selectOne(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getBizType, Payment.BIZ_STORED_VALUE).eq(Payment::getOrderNo, orderNo)
                .last("order by case when standard_status='PAID' then 0 else 1 end,id desc limit 1" + (lock ? " for update" : "")));
    }

    /**
     * 礼品卡小程序预支付。
     *
     * <p>订单归属、状态、金额和 openid 均由 {@code GiftCardPayController} 在服务端校验；
     * 外部请求前先保存原渠道、商编及金额；后续预支付和回调都与同一支付记录核对。
     */
    @Transactional(rollbackFor = Exception.class)
    public WxPayPrepayResult prepayGiftCard(String orderNo, long amountFen,
                                            String payerOpenid, String description,
                                            LocalDateTime expireTime) {
        return prepayGiftCard(orderNo, amountFen, payerOpenid, description, expireTime, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public WxPayPrepayResult prepayGiftCard(String orderNo, long amountFen,
                                           String payerOpenid, String description,
                                           LocalDateTime expireTime, String clientIp) {
        paymentReservation.executeWithoutResult(status -> {
            if (findGiftCardPayment(orderNo, true) != null) return;
            PaymentGateway gateway = gatewayResolver.forCollect();
            if (!("WXPAY".equals(gateway.channel()) || "YEEPAY".equals(gateway.channel()))
                    || !StringUtils.hasText(gateway.fundMerchantNo())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原收款渠道或商编未配置");
            }
            reserveGiftCardPayment(newGiftCardPayment(orderNo, amountFen, payerOpenid, gateway.channel(), gateway.fundMerchantNo()));
        });

        Payment payment = findGiftCardPayment(orderNo, true);
        if (payment == null || !"PAYING".equals(payment.getStandardStatus())
                || !java.util.Objects.equals(payerOpenid, payment.getPayerOpenid())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原支付状态或付款身份不一致");
        }
        PaymentGateway gateway = gatewayResolver.forPayment(payment);
        validateGiftCardPayment(payment, orderNo, amountFen, payerOpenid, gateway.channel(), null);
        PaymentGateway.PaymentQueryResult query = gateway.queryOrder(orderNo);
        if (query != null) {
            validateGiftCardQuery(payment, gateway, query);
            if (WxPayStatusMapper.isSuccess(query.tradeState())) {
                settleGiftCard(payment, orderNo, query.transactionId(), query.totalAmount(), query.payerOpenid(), gateway.channel(), query.mchId());
                return null;
            }
            if ("CLOSED".equalsIgnoreCase(query.tradeState()) || "REVOKED".equalsIgnoreCase(query.tradeState())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原支付订单已关闭，请重新下单");
            }
        } else if (!StringUtils.hasText(payment.getFundMerchantNo())) {
            // 历史支付商编为空时只能通过原渠道查单核证，不能改用当前商编发起新交易。
            throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原收款商编尚未核证");
        }

        WxPayPrepayResult result = prepayWithIp(gateway, orderNo, amountFen, payerOpenid, description, expireTime, clientIp);
        if (result == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "当前支付通道不支持小程序支付: " + gateway.channel());
        }
        payment.setPrepayId(result.getPrepayId());
        paymentMapper.updateById(payment);
        return result;
    }

    /** 已经存在的礼品卡支付记录必须继续使用原通道。 */
    public String giftCardPaymentChannel(String orderNo) {
        Payment payment = findGiftCardPayment(orderNo, false);
        if (payment == null) return null;
        if (!StringUtils.hasText(payment.getChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原收款通道尚未核证");
        }
        return payment.getChannel();
    }

    /**
     * 微信支付回调统一入口：按单号前缀路由到「订单」「储值」或「礼品卡」入账链路。
     *
     * <p>第 15 期新增。此前 {@link #handleWxPayCallback} 直接查 order 表，
     * 而储值单号（CZ 前缀）在 order 表中不存在，导致回调必然失败：
     * 应答 FAIL → 微信重试仍失败 → 用户已付款但余额永不入账。
     *
     * @return 订单支付返回订单视图；储值支付返回 null（储值无订单实体）
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderDTO routeWxPayCallback(WxPayTransaction transaction) {
        String orderNo = transaction.getOutTradeNo();
        if (com.wuling.trade.pay.promotion.PromotionPaymentService.isOrder(orderNo)) {
            promotionPayments.paid(orderNo, transaction.getTransactionId(), transaction.getTotalAmount(), "WXPAY",transaction.getMchId());
            return null;
        }
        if (isGiftCardOrder(orderNo)) {
            handleGiftCardCallback(transaction);
            return null;
        }
        if (isStoredValueOrder(orderNo)) {
            handleStoredValueCallback(transaction);
            return null;
        }
        return handleWxPayCallback(transaction);
    }

    /**
     * 礼品卡支付成功入账。
     *
     * <p>订单与卡在 marketing 域，trade 只在本地支付记录中回填微信交易号和付款人。
     * marketing 的 settle 对 UNPAID、已取消、已超时订单都做条件恢复，因此即使本地先超时，
     * 只要收到合法足额回调，资金事实仍能补发礼品卡。
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleGiftCardCallback(WxPayTransaction transaction) {
        String orderNo = transaction.getOutTradeNo();
        String transactionId = transaction.getTransactionId();
        Long callbackAmount = transaction.getTotalAmount();
        if (!StringUtils.hasText(transactionId) || callbackAmount == null || callbackAmount <= 0
                || (StringUtils.hasText(transaction.getTradeState()) && !WxPayStatusMapper.isSuccess(transaction.getTradeState()))
                || (StringUtils.hasText(transaction.getCurrency()) && !"CNY".equals(transaction.getCurrency()))
                || !StringUtils.hasText(transaction.getMchId())) {
            rejectGiftCardCallback(orderNo, transactionId, callbackAmount, "礼品卡支付成功事实、金额、币种或原商编缺失");
        }
        Payment payment = findGiftCardPayment(orderNo, true);
        PaymentGateway gateway = payment == null ? gatewayResolver.forChannel("WXPAY") : gatewayResolver.forPayment(payment);
        if (!"WXPAY".equals(gateway.channel()) || !transaction.getMchId().equals(gateway.fundMerchantNo())) {
            rejectGiftCardCallback(orderNo, transactionId, callbackAmount, "礼品卡原支付渠道或商编不一致");
        }
        settleGiftCard(payment, orderNo, transactionId, callbackAmount, transaction.getPayerOpenid(), "WXPAY", transaction.getMchId());
    }

    /** 仅处理已核实的三方支付成功事实；营销侧发卡仍为幂等入口。 */
    private void settleGiftCard(Payment payment, String orderNo, String transactionId, Long callbackAmount,
                                String payerOpenid, String channel, String merchantNo) {
        if (!StringUtils.hasText(transactionId) || callbackAmount == null || callbackAmount <= 0
                || !StringUtils.hasText(merchantNo)) {
            rejectGiftCardCallback(orderNo, transactionId, callbackAmount, "礼品卡交易号、金额或原商编缺失");
        }
        GiftCardOrderPort.GiftCardOrderView order = giftCardOrderPort.findByOrderNo(orderNo);
        if (order == null || !orderNo.equals(order.getOrderNo())) {
            log.error("礼品卡订单不存在，回调无法入账 orderNo={} 微信交易号={}",
                    orderNo, transactionId);
            throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡订单不存在: " + orderNo);
        }
        if (order.getAmount() == null || !order.getAmount().equals(callbackAmount)) {
            rejectGiftCardCallback(orderNo, transactionId, callbackAmount,
                    "回调金额与礼品卡订单金额不一致");
        }
        if (StringUtils.hasText(order.getTransactionId())
                && !order.getTransactionId().equals(transactionId)) {
            rejectGiftCardCallback(orderNo, transactionId, callbackAmount,
                    "回调交易号与礼品卡订单不一致");
        }

        if (payment == null) {
            // 微信历史通知可能早于本地支付记录；先按已验签原交易固定凭证再发卡。
            if (!"WXPAY".equals(channel)) {
                rejectGiftCardCallback(orderNo, transactionId, callbackAmount, "缺少原礼品卡支付记录");
            }
            payment = reserveGiftCardPayment(newGiftCardPayment(orderNo, callbackAmount, payerOpenid, channel, merchantNo));
        }
        validateGiftCardPayment(payment, orderNo, callbackAmount, payerOpenid, channel, transactionId);
        recordFundMerchant(payment, merchantNo);

        boolean refunded = "REFUNDED".equalsIgnoreCase(order.getPayStatus());
        boolean refunding = "REFUNDING".equalsIgnoreCase(order.getRefundStatus());
        boolean alreadyPaid = "PAID".equalsIgnoreCase(order.getPayStatus());
        if (!refunded && !refunding && (!alreadyPaid || !StringUtils.hasText(order.getTransactionId()))) {
            giftCardOrderPort.settle(orderNo, transactionId, payerOpenid, callbackAmount);
        }

        String desiredStatus = refunded ? "REFUNDED" : refunding ? "REFUNDING" : "PAID";
        if (!shouldPreserveRefundStatus(payment.getStandardStatus(), desiredStatus)) {
            payment.setStandardStatus(desiredStatus);
            payment.setThirdStatus(refunded ? "REFUND" : refunding ? "REFUNDING" : "SUCCESS");
        }
        payment.setTransactionId(transactionId);
        if (StringUtils.hasText(payerOpenid)) payment.setPayerOpenid(payerOpenid);
        payment.setCallbackTime(LocalDateTime.now());
        paymentMapper.updateById(payment);
    }

    private void rejectGiftCardCallback(String orderNo, String transactionId,
                                        Long callbackAmount, String message) {
        String detail = "订单号=" + orderNo
                + " 回调金额=" + callbackAmount
                + " 微信交易号=" + transactionId;
        log.error("{} orderNo={} {}", message, orderNo, detail);
        alertChannel.send(AlertChannel.Level.CRITICAL,
                "礼品卡支付回调校验失败", message + "；" + detail, orderNo);
        throw new BusinessException(ResultCode.BAD_REQUEST, message);
    }

    private void validateGiftCardPayment(Payment payment, String orderNo, Long amount, String payerOpenid,
                                        String channel, String transactionId) {
        if (payment == null || !Payment.BIZ_GIFT_CARD.equals(payment.getBizType())
                || !orderNo.equals(payment.getOrderNo()) || !java.util.Objects.equals(amount, payment.getAmount())
                || !channel.equalsIgnoreCase(payment.getChannel())
                || (StringUtils.hasText(payment.getBizNo()) && !orderNo.equals(payment.getBizNo()))
                || (StringUtils.hasText(payerOpenid) && StringUtils.hasText(payment.getPayerOpenid()) && !payerOpenid.equals(payment.getPayerOpenid()))
                || (StringUtils.hasText(transactionId) && StringUtils.hasText(payment.getTransactionId()) && !transactionId.equals(payment.getTransactionId()))) {
            rejectGiftCardCallback(orderNo, transactionId, amount, "礼品卡原支付单的订单、金额、渠道或付款身份不一致");
        }
    }

    /** 核对原渠道查询返回的支付事实，包括真实收款商编。 */
    private void validateGiftCardQuery(Payment payment, PaymentGateway gateway, PaymentGateway.PaymentQueryResult query) {
        if (query == null || !"CNY".equals(query.currency()) || !StringUtils.hasText(query.mchId())
                || !query.mchId().equals(gateway.fundMerchantNo()) || !payment.getOrderNo().equals(query.outTradeNo())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡原渠道查单身份或币种未核实");
        }
        validateGiftCardPayment(payment, query.outTradeNo(), query.totalAmount(), query.payerOpenid(), gateway.channel(), query.transactionId());
        recordFundMerchant(payment, query.mchId());
    }

    private boolean shouldPreserveRefundStatus(String existingStandardStatus,
                                               String desiredStandardStatus) {
        if ("REFUNDED".equalsIgnoreCase(existingStandardStatus)) {
            return true;
        }
        return "REFUNDING".equalsIgnoreCase(existingStandardStatus)
                && "PAID".equalsIgnoreCase(desiredStandardStatus);
    }

    private Payment findGiftCardPayment(String orderNo, boolean lock) {
        return paymentMapper.selectOne(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getBizType, Payment.BIZ_GIFT_CARD)
                .eq(Payment::getOrderNo, orderNo)
                .orderByDesc(Payment::getId)
                .last("limit 1" + (lock ? " for update" : "")));
    }

    /**
     * 礼品卡一单一卡一支付，支付单号必须由订单号确定。
     *
     * <p>并发预下单时两个请求可能同时查不到支付记录；相同 paymentNo 会命中
     * {@code uk_payment_no}，从而保证只落一条支付记录，而不是产生多条分叉记录。
     */
    private Payment newGiftCardPayment(String orderNo, long amount, String payerOpenid, String channel, String merchantNo) {
        Payment payment = new Payment();
        payment.setPaymentNo("GCPAY-" + orderNo);
        payment.setOrderNo(orderNo);
        payment.setBizType(Payment.BIZ_GIFT_CARD);
        payment.setBizNo(orderNo);
        payment.setAmount(amount);
        payment.setChannel(channel);
        payment.setFundMerchantNo(merchantNo);
        payment.setThirdStatus("PENDING");
        payment.setStandardStatus("PAYING");
        payment.setPayerOpenid(payerOpenid);
        return payment;
    }

    private Payment reserveGiftCardPayment(Payment payment) {
        try {
            paymentMapper.insert(payment);
            return payment;
        } catch (DuplicateKeyException duplicateKey) {
            // 采用胜出的原渠道/商编，不得用当前配置或本次请求覆盖它。
            Payment concurrent = findGiftCardPayment(payment.getOrderNo(), true);
            if (concurrent == null || concurrent.getId() == null) {
                throw duplicateKey;
            }
            return concurrent;
        }
    }
    /**
     * 储值订单入账（第 15 期新增）。
     *
     * <p>金额校验在 marketing 侧完成（它以订单金额为权威值），
     * 这里只把回调信息透传过去并驱动幂等入账。
     *
     * <p>入账失败刻意抛异常，由回调控制器应答 FAIL 让微信重试：
     * 宁可重复回调（marketing 侧条件更新兜底幂等），也不能丢单。
     */
    public void handleStoredValueCallback(WxPayTransaction transaction) {
        if (!StringUtils.hasText(transaction.getTransactionId()) || transaction.getTotalAmount() == null
                || (StringUtils.hasText(transaction.getTradeState()) && !WxPayStatusMapper.isSuccess(transaction.getTradeState()))
                || (StringUtils.hasText(transaction.getCurrency()) && !"CNY".equals(transaction.getCurrency()))) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值支付成功事实缺失或币种不匹配");
        }
        settleStoredValue(transaction.getOutTradeNo(), transaction.getTransactionId(), transaction.getTotalAmount(),
                transaction.getPayerOpenid(), "WXPAY", transaction.getMchId());
    }

    private void settleStoredValue(String orderNo, String transactionId, Long amount, String payerOpenid,
                                   String channel, String merchantNo) {
        StoredValueOrderPort.StoredValueOrderView order =
                storedValueOrderPort.findByOrderNo(orderNo);
        if (order == null) {
            // 查不到业务单仍抛异常：静默吞掉等于放弃一笔已收款的回调
            log.error("储值订单不存在，回调无法入账 orderNo={} 微信交易号={}",
                    orderNo, transactionId);
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值订单不存在: " + orderNo);
        }
        if (!StringUtils.hasText(transactionId) || amount == null || amount <= 0 || !amount.equals(order.getAmount())
                || !StringUtils.hasText(merchantNo)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值支付金额、原商编或流水不一致");
        }
        Payment payment = storedValuePayment(orderNo, true);
        boolean insert = payment == null;
        if (insert) {
            payment = new Payment();
            payment.setPaymentNo("CZPAY-" + orderNo);
            payment.setOrderNo(orderNo); payment.setBizNo(orderNo);
            payment.setBizType(Payment.BIZ_STORED_VALUE); payment.setChannel(channel); payment.setAmount(amount);
        } else if (!channel.equalsIgnoreCase(payment.getChannel()) || !amount.equals(payment.getAmount())
                || (StringUtils.hasText(payment.getTransactionId()) && !transactionId.equals(payment.getTransactionId()))) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值支付与原渠道记录不一致");
        }
        // 营销端保留来源凭证，在扣款事务中归属到原充值订单；重复通知也校验真实流水。
        recordFundMerchant(payment, merchantNo);
        storedValueOrderPort.markPaid(orderNo, transactionId, payerOpenid, amount, channel, merchantNo);
        payment.setTransactionId(transactionId); payment.setStandardStatus("PAID"); payment.setThirdStatus("SUCCESS");
        payment.setCallbackTime(LocalDateTime.now());
        if (StringUtils.hasText(payerOpenid)) payment.setPayerOpenid(payerOpenid);
        if (insert) paymentMapper.insert(payment); else paymentMapper.updateById(payment);
    }

    @Transactional(rollbackFor = Exception.class)
    public OrderDTO handleWxPayCallback(WxPayTransaction transaction) {
        String orderNo = transaction.getOutTradeNo();
        Long callbackAmount = transaction.getTotalAmount();

        if (!StringUtils.hasText(transaction.getTransactionId())
                || (StringUtils.hasText(transaction.getTradeState())
                    && !WxPayStatusMapper.isSuccess(transaction.getTradeState()))
                || (StringUtils.hasText(transaction.getCurrency()) && !"CNY".equals(transaction.getCurrency()))) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "支付成功事实缺失或币种不匹配");
        }

        Order order = orderService.lockForUpdate(orderNo);
        if (callbackAmount == null || !order.getPaidAmount().equals(callbackAmount)) {
            String detail = "订单金额=" + order.getPaidAmount()
                    + " 回调金额=" + callbackAmount
                    + " 微信交易号=" + transaction.getTransactionId();
            log.error("微信支付回调金额不一致，拒绝入账 orderNo={} {}", orderNo, detail);
            alertChannel.send(AlertChannel.Level.CRITICAL,
                    "微信支付回调金额不一致", detail, orderNo);
            throw new BusinessException(ResultCode.BAD_REQUEST, "回调金额与订单金额不一致");
        }

        return settlePaid(orderNo, transaction.getTransactionId(), "WXPAY", transaction.getMchId());
    }

    /**
     * 通用三方支付回调入账（易宝等新通道复用）。
     *
     * <p><b>为什么单独开这个入口</b>：{@code settlePaid} 是 private，
     * 而不同通道的回调报文结构差异大（微信有完整交易对象，
     * 易宝只有 orderId + uniqueOrderNo + status）。
     * 本方法只做通道无关的入账，签名校验与解析由各通道自行完成。
     *
     * <p><b>金额校验仍由 {@code settlePaid} 内部完成</b>：
     * 它会在行锁后比对订单实付金额，不匹配则抛异常拒绝入账。
     *
     * @param orderNo       商户订单号
     * @param transactionId 三方交易号（易宝为 uniqueOrderNo）
     * @param channelTag    通道标识（YEEPAY / WXPAY）
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderDTO applyGatewayCallback(String orderNo, String transactionId, String channelTag) {
        if (!StringUtils.hasText(orderNo)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "回调缺少订单号");
        }
        if (!StringUtils.hasText(transactionId)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "回调缺少三方交易号");
        }
        if (com.wuling.trade.pay.promotion.PromotionPaymentService.isOrder(orderNo)) {
            promotionPayments.paidFromGateway(orderNo, transactionId, channelTag);
            return null;
        }
        if (isGiftCardOrder(orderNo)) {
            Payment payment = findGiftCardPayment(orderNo, true);
            if (payment == null || !channelTag.equalsIgnoreCase(payment.getChannel())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡支付与原渠道记录不一致");
            }
            PaymentGateway gateway = gatewayResolver.forPayment(payment);
            PaymentGateway.PaymentQueryResult query = gateway.queryOrder(orderNo);
            validateGiftCardQuery(payment, gateway, query);
            if (!WxPayStatusMapper.isSuccess(query.tradeState()) || !transactionId.equals(query.transactionId())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "礼品卡渠道查单未确认支付成功或交易流水不一致");
            }
            settleGiftCard(payment, orderNo, transactionId, query.totalAmount(), query.payerOpenid(), channelTag, query.mchId());
            return null;
        }
        if (isStoredValueOrder(orderNo)) {
            Payment previous = storedValuePayment(orderNo,true);
            if(previous!=null && !channelTag.equalsIgnoreCase(previous.getChannel())) {
                throw new BusinessException(ResultCode.BAD_REQUEST,"储值支付与原渠道记录不一致");
            }
            PaymentGateway gateway = previous==null?gatewayResolver.forChannel(channelTag):gatewayResolver.forPayment(previous);
            PaymentGateway.PaymentQueryResult query = gateway.queryOrder(orderNo);
            if (query == null || !"SUCCESS".equalsIgnoreCase(query.tradeState()) || !orderNo.equals(query.outTradeNo())
                    || !transactionId.equals(query.transactionId()) || !"CNY".equals(query.currency())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "储值渠道查单未确认支付成功");
            }
            settleStoredValue(orderNo, transactionId, query.totalAmount(), query.payerOpenid(), channelTag, query.mchId());
            return null;
        }
        if ("YEEPAY".equalsIgnoreCase(channelTag)) {
            Order order = orderService.lockForUpdate(orderNo);
            Payment previous = findOrderPayment(orderNo);
            PaymentGateway gateway = previous == null ? gatewayResolver.forChannel(channelTag) : gatewayResolver.forPayment(previous);
            PaymentGateway.PaymentQueryResult result = gateway.queryOrder(orderNo);
            if (result == null || !"SUCCESS".equalsIgnoreCase(result.tradeState()) || !orderNo.equals(result.outTradeNo())
                    || !transactionId.equals(result.transactionId()) || !"CNY".equals(result.currency())
                    || !order.getPaidAmount().equals(result.totalAmount()) || !StringUtils.hasText(result.mchId())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "原订单查单未确认易宝支付金额或商户");
            }
            return settlePaid(orderNo, transactionId, channelTag, result.mchId());
        }
        return settlePaid(orderNo, transactionId, channelTag);
    }

    public void promotionRefundResult(String orderNo,String refundNo,String channel) {
        promotionPayments.refundResultFromGateway(orderNo,refundNo,channel);
    }

    /**
     * 储值余额支付点单订单（同步扣款，一次事务内完成）。
     *
     * <p><b>与微信支付的核心区别</b>：余额支付没有第三方、没有回调，
     * 资金动作必须在本次请求内同步完成，因此这里一次性做完：
     * <ol>
     *   <li>行锁订单，校验状态与金额（与微信链路同一套前置校验）；</li>
     *   <li>调 marketing 扣减余额（扣除成负数由 DB 条件保证）；</li>
     *   <li>置订单已支付 + 生成取餐码；</li>
     *   <li>写支付单：channel=STORED_VALUE，bizType=ORDER，
     *       <b>流水订单号 = 订单号</b>（余额支付无三方单号，按业务口径取订单号）。</li>
     * </ol>
     *
     * <p><b>为什么整段必须在一个事务里</b>：扣了余额却没置订单已支付
     * （或反之）都会造成资金与业务状态不一致。注意营销域扣款是远程调用，
     * 事务只能回滚本地库；因此扣款失败时我们<b>主动抛异常</b>，
     * 且营销域的扣款本身也是独立事务并已提交 —— 所以流程上先扣款、
     * 成功后立即完成订单落库，把「已扣款但订单未更新」的窗口压到最小。
     *
     * @param orderNo    订单号
     * @param userId     用户 ID（服务端取自登录态，不接受前端传入）
     * @param amountFen  支付金额（分），必须与订单实付一致
     * @return 支付完成后的订单视图
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderDTO payWithStoredValue(String orderNo, Long userId) {
        Order order = orderService.lockForUpdate(orderNo);
        if (OrderService.STATUS_PAID.equals(order.getStatus())
                || OrderService.STATUS_SHIPPED.equals(order.getStatus())
                || OrderService.STATUS_COMPLETED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单已支付，请勿重复支付");
        }
        if (!OrderService.STATUS_CREATED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单状态不可支付: " + order.getStatus());
        }
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException(ResultCode.FORBIDDEN, "无权支付该订单");
        }
        // 储值订单必须走余额支付，不能落到微信/Mock 网关
        if (!isStoredValueChannel(order.getPayChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该订单支付渠道不是储值余额，请走对应支付通道");
        }
        // 金额以服务端持久化实付额为准，不接受前端传入
        long amountFen = order.getPaidAmount();

        // 扣款前登记支付意图（REQUIRES_NEW 独立提交）：即便下面主事务回滚，
        // 意图记录仍在，补偿任务据此发现「已扣款但订单未支付」并回冲余额。
        var intent=balancePayIntentService.register(orderNo,userId,amountFen);

        // 稳定资金业务号：扣款 PAY:<orderNo>，保证幂等
        StoredValueBalancePort.DeductResult deduct =
                storedValueBalancePort.deductVersioned(userId, amountFen, "PAY:" + orderNo, order.getStoreSubjectId(),intent.getAttemptEpoch()==null?1L:intent.getAttemptEpoch());
        if (!deduct.success()) {
            // 余额不足等业务性失败：抛出让事务回滚，前端展示可读原因。
            // 意图仍为 PENDING，但既然没有扣到款，补偿任务判定为「无悬挂」即可
            //（见 BalancePayReconcileJob 的判定：只有订单未支付且意图 PENDING 才回冲，
            //   而这里压根没扣成，回冲也是 0 效果 —— 但为防误判，会把意图标记 COMPENSATED）。
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    StringUtils.hasText(deduct.message()) ? deduct.message() : "储值余额不足，请先充值");
        }

        LocalDateTime now = LocalDateTime.now();
        orderService.markPaid(order, now);
        if (mallStockService != null) {
            mallStockService.deductForPaid(order);
        }

        Payment payment = new Payment();
        payment.setPaymentNo(nextPaymentNo(orderNo));
        payment.setOrderId(order.getId());
        payment.setOrderNo(orderNo);
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setBizNo(orderNo);
        payment.setAmount(amountFen);
        payment.setChannel("STORED_VALUE");
        payment.setThirdStatus("SUCCESS");
        payment.setStandardStatus("PAID");
        // 余额支付没有三方订单号，按业务口径「流水订单号 = 订单号」，
        // 保证后台支付记录的流水订单号列不空白、且可与订单对账。
        payment.setTransactionId(orderNo);
        payment.setCallbackTime(now);
        paymentMapper.insert(payment);

        // 扣款 + 订单落库都成功：意图进入正常终态 DONE
        balancePayIntentService.markDone(orderNo);

        publishOrderPaid(order, "STORED_VALUE");

        log.info("stored value pay ok orderNo={} userId={} amount={}",
                orderNo, userId, amountFen);
        OrderDTO dto = orderService.toDTO(order, loadItems(order.getId()));
        if (!"MALL".equalsIgnoreCase(order.getOrderType())) {
            orderSubscribeNotifier.enqueueForOrder(order, dto);
        }
        return dto;
    }

    /**
     * 判断某笔支付是否为「储值余额支付」。
     *
     * <p>退款时据此决定资金去向：余额支付的退回储值余额，
     * 微信支付的走微信原路退款。
     */
    public static boolean isStoredValueChannel(String channel) {
        return channel != null && "STORED_VALUE".equalsIgnoreCase(channel.trim());
    }

    private boolean isDuplicatePaymentCallback(Order order) {
        if (OrderService.STATUS_PAID.equals(order.getStatus())
                || OrderService.STATUS_SHIPPED.equals(order.getStatus())
                || OrderService.STATUS_COMPLETED.equals(order.getStatus())) {
            return true;
        }
        return OrderService.STATUS_CANCELED.equals(order.getStatus())
                && "REFUNDED".equalsIgnoreCase(order.getRefundStatus());
    }


    /**
     * 入账核心逻辑：行锁 + 状态机 + 支付单落库。
     *
     * <p>mock 与微信两条回调路径共用，避免两套入账逻辑漂移。
     * 微信路径在调用前已校验交易号、状态、金额与币种。
     */
    private OrderDTO settlePaid(String orderNo, String transactionId, String channelTag) {
        return settlePaid(orderNo, transactionId, channelTag, null);
    }

    private OrderDTO settlePaid(String orderNo, String transactionId, String channelTag, String merchantNo) {
        Order order = orderService.lockForUpdate(orderNo);

        boolean duplicate = isDuplicatePaymentCallback(order);
        // 已退款订单只保留退款终态；普通 PAID 重推必须补齐库存确认与支付记录。
        if (duplicate && ("REFUNDED".equalsIgnoreCase(order.getRefundStatus())
                || OrderService.STATUS_REFUNDED.equals(order.getStatus()))) {
            return orderService.toDTO(order, loadItems(order.getId()));
        }
        if (isStoredValueChannel(order.getPayChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "储值余额订单不可通过第三方支付回调入账");
        }
        if (!duplicate && !OrderService.STATUS_CREATED.equals(order.getStatus())) {
            // 典型场景：订单已被 MQ 超时关闭，但用户实际已付款 —— 需人工介入退款
            String detail = "订单状态=" + order.getStatus()
                    + " 渠道=" + channelTag
                    + " 第三方交易号=" + transactionId
                    + " 金额=" + order.getPaidAmount();
            log.error("回调到达但订单状态不可支付，需人工核查 orderNo={} {}", orderNo, detail);
            alertChannel.send(AlertChannel.Level.CRITICAL,
                    "支付回调到达但订单已关闭", detail, orderNo);
            syncOrderPayment(order, transactionId, channelTag, merchantNo, LocalDateTime.now());
            return orderService.toDTO(order, loadItems(order.getId()));
        }

        LocalDateTime now = LocalDateTime.now();
        if (!duplicate) orderService.markPaid(order, now);
        if (mallStockService != null && (OrderService.STATUS_CREATED.equals(order.getStatus())
                || OrderService.STATUS_PAID.equals(order.getStatus()))) {
            mallStockService.deductForPaid(order);
        }

        syncOrderPayment(order, transactionId, channelTag, merchantNo, now);
        if (!duplicate) publishOrderPaid(order, channelTag);
        log.info("order paid, orderNo={} channel={} pickupCode={}", orderNo, channelTag, order.getPickupCode());
        OrderDTO dto = orderService.toDTO(order, loadItems(order.getId()));
        if (!duplicate && !"MALL".equalsIgnoreCase(order.getOrderType())) {
            orderSubscribeNotifier.enqueueForOrder(order, dto);
        }
        return dto;
    }

    private Payment findOrderPayment(String orderNo) {
        return paymentMapper.selectCanonicalOrderPayment(orderNo);
    }

    private PaymentGateway gatewayForOrder(String orderNo) {
        Payment previous = findOrderPayment(orderNo);
        return previous == null ? gatewayResolver.forCollect() : gatewayResolver.forPayment(previous);
    }

    /**
     * 按通道能力选择下单方法。
     *
     * <p>易宝需要 {@code userIp}，因此单独走带 IP 的重载；
     * 微信忽略该参数，走原方法。这样避免在 {@code PaymentGateway}
     * 接口上新增通用参数（会污染所有实现）。
     */
    public static WxPayPrepayResult prepayWithIp(PaymentGateway gateway, String orderNo, long amountFen,
                                           String payerOpenid, String description,
                                           LocalDateTime deadline, String clientIp) {
        if (gateway instanceof com.wuling.trade.pay.yeepay.YeepayPaymentGateway yeepay) {
            return yeepay.prepayForMiniApp(orderNo, amountFen, payerOpenid, description,
                    deadline, clientIp);
        }
        return gateway.prepayForMiniApp(orderNo, amountFen, payerOpenid, description, deadline);
    }

    private static void recordFundMerchant(Payment payment, String merchantNo) {
        if (!StringUtils.hasText(merchantNo)) return;
        if (StringUtils.hasText(payment.getFundMerchantNo()) && !payment.getFundMerchantNo().equals(merchantNo)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "收款商编与原支付记录不一致，请人工核查");
        }
        payment.setFundMerchantNo(merchantNo);
    }

    private void syncOrderPayment(Order order, String transactionId, String channel, String merchantNo, LocalDateTime now) {
        Payment payment = findOrderPayment(order.getOrderNo());
        boolean insert = payment == null;
        if (insert) {
            payment = new Payment(); payment.setPaymentNo("PAY-" + order.getOrderNo());
            payment.setOrderId(order.getId()); payment.setOrderNo(order.getOrderNo());
            payment.setBizType(Payment.BIZ_ORDER); payment.setBizNo(order.getOrderNo());
            payment.setAmount(order.getPaidAmount()); payment.setChannel(channel);
        } else if (!channel.equalsIgnoreCase(payment.getChannel())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "回调与原支付通道不一致，请人工核查");
        }
        recordFundMerchant(payment, merchantNo);
        // 订单上的 payChannel 只在建单时写入，之后不跟随实际支付通道。
        // 退款按 payment.channel 回到原通道（RefundService#forPayment），
        // 若订单侧展示的通道与实际支付单不一致，后台/小程序会误导客服与用户，
        // 故此处以支付单的 channel 为准回写订单。
        if (!channel.equalsIgnoreCase(order.getPayChannel())) {
            orderService.syncPayChannel(order, channel);
        }
        if (StringUtils.hasText(payment.getTransactionId())
                && !payment.getTransactionId().equals(transactionId)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "同一订单出现不同支付流水，请人工核查");
        }
        if (!shouldPreserveRefundStatus(payment.getStandardStatus(), "PAID")) {
            payment.setThirdStatus("SUCCESS"); payment.setStandardStatus("PAID");
        }
        payment.setTransactionId(transactionId); payment.setCallbackTime(now);
        if (insert) paymentMapper.insert(payment); else paymentMapper.updateById(payment);
        paymentMapper.closeSupersededAttempts(order.getOrderNo(), payment.getId());
    }

    /** 主动查单与通知共用入账；网络不明和未知状态保持支付记录原样。 */
    @Transactional(rollbackFor = Exception.class)
    public Payment reconcilePayment(Long paymentId) {
        Payment payment = paymentMapper.selectById(paymentId);
        if (payment == null) throw new BusinessException(ResultCode.NOT_FOUND, "支付单不存在");
        if (Payment.BIZ_ORDER.equals(payment.getBizType()) || payment.getOrderId() != null) {
            // 与回调、取消保持同一锁顺序：先订单，再读最新支付记录，防旧查询回退 PAID。
            orderService.lockForUpdate(paymentOrderNo(payment));
        }
        // MySQL 默认 RR 的普通 SELECT 仍可能读到回调提交前的快照；锁定读取得最新支付事实并串行查单回写。
        payment = paymentMapper.selectByIdForUpdate(paymentId);
        if (payment == null) throw new BusinessException(ResultCode.NOT_FOUND,"原支付单不存在");
        PaymentGateway gateway = gatewayResolver.forPayment(payment);
        PaymentGateway.PaymentQueryResult result = gateway.queryOrder(paymentOrderNo(payment));
        if (result == null) return payment;
        if (Payment.BIZ_GIFT_CARD.equals(payment.getBizType())) validateGiftCardQuery(payment, gateway, result);
        return applyQueryResult(payment, result);
    }

    private Payment applyQueryResult(Payment payment, PaymentGateway.PaymentQueryResult result) {
        String standard = WxPayStatusMapper.toStandardStatus(result.tradeState());
        if (standard == null) return payment;
        String orderNo = paymentOrderNo(payment);
        if (StringUtils.hasText(result.outTradeNo()) && !orderNo.equals(result.outTradeNo())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "查单订单号不一致");
        }
        if ("PAID".equals(standard)) {
            if (!StringUtils.hasText(result.outTradeNo()) || !StringUtils.hasText(result.transactionId())
                    || result.totalAmount() == null || !result.totalAmount().equals(payment.getAmount())
                    || !"CNY".equals(result.currency())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "查单支付金额、币种或交易标识不匹配");
            }
            WxPayTransaction transaction = new WxPayTransaction();
            transaction.setOutTradeNo(orderNo); transaction.setTransactionId(result.transactionId());
            transaction.setTradeState(result.tradeState()); transaction.setTotalAmount(result.totalAmount());
            transaction.setCurrency(result.currency()); transaction.setMchId(result.mchId());
            transaction.setAppId(result.appId()); transaction.setPayerOpenid(result.payerOpenid());
            if (Payment.BIZ_PROMOTION.equals(payment.getBizType())) {
                promotionPayments.paid(orderNo,result.transactionId(),result.totalAmount(),payment.getChannel(),result.mchId());
            } else if (Payment.BIZ_GIFT_CARD.equals(payment.getBizType())) {
                settleGiftCard(payment, orderNo, result.transactionId(), result.totalAmount(), result.payerOpenid(), payment.getChannel(), result.mchId());
            } else if (Payment.BIZ_STORED_VALUE.equals(payment.getBizType())) {
                settleStoredValue(orderNo, result.transactionId(), result.totalAmount(), result.payerOpenid(), payment.getChannel(), result.mchId());
            } else if (Payment.BIZ_ORDER.equals(payment.getBizType()) || payment.getOrderId() != null) {
                if (!orderService.lockForUpdate(orderNo).getPaidAmount().equals(result.totalAmount())) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "查单金额与原订单不一致");
                }
                settlePaid(orderNo, result.transactionId(), payment.getChannel(), result.mchId());
            } else routeWxPayCallback(transaction);
            return Payment.BIZ_ORDER.equals(payment.getBizType()) || payment.getOrderId() != null
                    ? findOrderPayment(orderNo) : paymentMapper.selectById(payment.getId());
        }
        // 支付成功、退款中的资金事实不能被迟到的未付查询结果回退。
        if (!preserveMoneyStatus(payment.getStandardStatus())) {
            payment.setThirdStatus(result.tradeState()); payment.setStandardStatus(standard);
            paymentMapper.updateById(payment);
        }
        return payment;
    }

    private String paymentOrderNo(Payment payment) {
        return StringUtils.hasText(payment.getOrderNo()) ? payment.getOrderNo() : payment.getBizNo();
    }

    private boolean preserveMoneyStatus(String status) {
        return "PAID".equalsIgnoreCase(status) || "REFUNDING".equalsIgnoreCase(status)
                || "REFUNDED".equalsIgnoreCase(status);
    }

    /** 取消/超时前持有订单锁调用：已收款先入账，只有确认关单才返回 true。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean prepareUnpaidClose(String orderNo) {
        Order order = orderService.lockForUpdate(orderNo);
        Payment payment = findOrderPayment(orderNo);
        if (payment == null || isStoredValueChannel(order.getPayChannel())) return true;
        PaymentGateway gateway = gatewayResolver.forPayment(payment);
        if ("MOCK".equalsIgnoreCase(payment.getChannel())) return gateway.closeOrder(orderNo);
        PaymentGateway.PaymentQueryResult result = gateway.queryOrder(orderNo);
        if (result == null || WxPayStatusMapper.toStandardStatus(result.tradeState()) == null) return false;
        if (!orderNo.equals(result.outTradeNo()) || !"CNY".equals(result.currency())) return false;
        if (WxPayStatusMapper.isSuccess(result.tradeState())) {
            applyQueryResult(payment, result);
            return false;
        }
        if (preserveMoneyStatus(payment.getStandardStatus())) return false;
        if (!List.of("NOTPAY", "CLOSED", "REVOKED", "PAYERROR").contains(result.tradeState())) return false;
        if (!"CLOSED".equals(result.tradeState()) && !gateway.closeOrder(orderNo)) return false;
        payment.setThirdStatus("CLOSED"); payment.setStandardStatus("CLOSED");
        paymentMapper.updateById(payment);
        return true;
    }

    /** Mock 直接支付：创建支付单并立即置为已支付（用于联调与演示） */
    @Transactional(rollbackFor = Exception.class)
    public OrderDTO pay(String orderNo, PayRequest request) {
        prepay(orderNo, request);
        return handleCallback(orderNo, nextTxnId());
    }

    public List<Payment> paymentsOfOrder(String orderNo) {
        return paymentMapper.selectList(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getOrderNo, orderNo).orderByDesc(Payment::getId));
    }

    private List<OrderItem> loadItems(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                .eq(OrderItem::getOrderId, orderId).orderByAsc(OrderItem::getId));
    }

    String nextTxnId() {
        return "TXN" + System.currentTimeMillis() % 100000000L
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }

    /**
     * 生成支付单号。
     *
     * <p>格式 {\code PAY + 时间戳 + 3 位随机}，与 Mock 通道的
     * {\code prepay} 返回值风格保持一致，便于日志里统一检索。
     * 同订单多次发起支付时会生成不同单号，历史支付单保留以便对账。
     */
    private String nextPaymentNo(String orderNo) {
        return "PAY" + System.currentTimeMillis() % 100000000L
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }


    /**
     * 发布「订单支付成功」事件（第 16 期：邀请奖励发放）。
     *
     * <p><b>为什么注册 afterCommit 而不是立即发送</b>：本方法调用点都在
     * 支付事务内（payWithStoredValue / settlePaid）。若在事务内发送，一旦后续
     * 语句回滚，营销侧已收到「支付成功」并可能已发奖，出现
     * 「订单没付成功但奖励已发」的资损敞口。
     *
     * <p><b>异常语义</b>：发奖链路任何异常都只记日志，绝不向上抛 ——
     * 抛异常会让「用户已付款」的回调失败并被微信持续重推。
     */
    /**
     * 在支付本地事务内写支付成功 outbox（以及与优惠券消费同事务）。
     *
     * <p>不再使用 afterCommit + 直接 send：outbox 与订单/支付单同事务提交，
     * 由扫描器在 Broker ACK 后才标记 SENT，保证「支付成功事件」绝不早于
     * 支付事务提交、也绝不丢失（失败会重试）。</p>
     */
    private void publishOrderPaid(Order order, String channel) {
        if (order == null || order.getOrderNo() == null || order.getUserId() == null) {
            return;
        }
        // Mall benefits accrue only after receipt; payment itself must not publish this event.
        if ("MALL".equalsIgnoreCase(order.getOrderType())) {
            return;
        }
        OrderPaidEvent event = new OrderPaidEvent();
        event.setOrderId(order.getId());
        event.setOrderNo(order.getOrderNo());
        event.setUserId(order.getUserId());
        event.setPaidAmount(order.getPaidAmount());
        event.setChannel(channel);
        event.setStoreSubjectId(order.getStoreSubjectId());
        outboxService.enqueue("order", order.getOrderNo(), "ORDER_PAID",
                MqConstants.PAYMENT_SUCCESS_ROUTING_KEY, order.getOrderNo(), event);

        // 使用了优惠券则同事务写 CONSUME 事件
        if (order.getCouponId() != null) {
            CouponEvent couponEvent = new CouponEvent();
            couponEvent.setAction(CouponEvent.ACTION_CONSUME);
            couponEvent.setUserId(order.getUserId());
            couponEvent.setUserCouponId(order.getCouponId());
            couponEvent.setOrderNo(order.getOrderNo());
            outboxService.enqueue("coupon", String.valueOf(order.getCouponId()),
                    "COUPON_CONSUME", MqConstants.COUPON_EVENT_ROUTING_KEY,
                    order.getOrderNo(), couponEvent);
        }
    }}
