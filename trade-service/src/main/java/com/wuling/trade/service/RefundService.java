package com.wuling.trade.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.event.CouponEvent;
import com.wuling.common.mq.event.OrderRefundedEvent;
import com.wuling.common.mq.event.MallPromotionMath;
import com.wuling.common.mq.event.MallPromotionSnapshot;
import com.wuling.common.outbox.OutboxService;
import com.wuling.trade.dto.OrderDTO;
import com.wuling.trade.entity.MallAfterSale;
import com.wuling.trade.entity.Order;
import com.wuling.trade.entity.OrderItem;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.entity.Refund;
import com.wuling.trade.mapper.OrderItemMapper;
import com.wuling.trade.mapper.OrderMapper;
import com.wuling.trade.mapper.MallAfterSaleMapper;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.mapper.RefundMapper;
import com.wuling.trade.pay.storedvalue.StoredValueBalancePort;
import com.wuling.trade.port.SettlementQueryPort;
import com.wuling.trade.port.SignedFundsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 整单退款（对齐方案 D-07 + 退款三态改造）。
 *
 * <p><b>退款状态机（2026-09 改造）</b>：
 * <ul>
 *   <li>{@code REFUNDING} —— 退款中：已受理、钱尚未到账（默认态）；</li>
 *   <li>{@code FAILED} —— 退款失败：同步下单失败或微信回调 ABNORMAL/CLOSED；</li>
 *   <li>{@code SUCCESS} —— 退款成功：微信退款结果通知 SUCCESS。</li>
 * </ul>
 *
 * <p><b>关键资金安全约束</b>：
 * <ol>
 *   <li>退款是<b>异步</b>的：微信接口返回受理成功只代表「已受理」，不代表钱已到账，
 *       最终结果以退款结果通知（{@code WxRefundNotifyController}）为准；</li>
 *   <li>订单主状态受理后保持 <b>PAID</b>：仅置
 *       {@code refund_status=PENDING}；退款成功才置 {@code CANCELED + refund_status=REFUNDED}，失败仍为 PAID；</li>
 *   <li>台账冲正（{@link OrderRefundedEvent}）<b>只在退款成功后发布</b>，
 *       否则「钱还没退、账先冲了」会造成资金对不上；</li>
 *   <li>退款成功后由 finance 按原结算记录逐账户扣回，余额不足时整批回滚并记录对账异常。</li>
 * </ol>
 */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 退款单状态：退款中 */
    public static final String STATUS_REFUNDING = "REFUNDING";
    /** 退款单状态：退款失败 */
    public static final String STATUS_FAILED = "FAILED";
    /** 退款单状态：退款成功 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final RefundMapper refundMapper;
    private final PaymentMapper paymentMapper;
    private final SettlementQueryPort settlementQueryPort;
    private final OrderService orderService;
    private final PaymentGatewayResolver gatewayResolver;
    private final OutboxService outboxService;
    private final StoredValueBalancePort storedValueBalancePort;
    private final MallStockService mallStockService;
    private final MallAfterSaleMapper afterSaleMapper;

    /** 延迟重查必须重新进入 Spring 事务代理。 */
    @Autowired
    private ObjectProvider<RefundService> self;

    /**
     * 是否启用「退款受理后即时重查」。
     *
     * <p>默认开启：微信退款回调（refund-notify）可能因域名不可达 / 验签失败而丢失，
     * 只靠定时兜底会让用户盯着「退款中」等待；受理后短延时主动查询一次可大幅压缩延迟。
     * 置 false 可关闭（仅用于排查「即时重查是否与回调相互干扰」）。
     */
    @Value("${app.refund.quick-recheck-enabled:true}")
    private boolean quickRecheckEnabled;

    /**
     * 即时重查的延迟（毫秒）。
     *
     * <p>退避太短会在微信尚未完成退款时白查一次（仍会由定时兜底接管），
     * 太长则延迟优势不明显；30 秒是「微信小额退款通常已到账」与「用户可接受等待」的折中。
     */
    @Value("${app.refund.quick-recheck-delay-ms:30000}")
    private long quickRecheckDelayMs;

    /**
     * 归集明细查询客户端（server 内部接口）。
     *
     * <p>用字段注入而非构造参数：RefundService 有两套构造重载，
     * 且单元测试大量使用 9 参版本，加参数会牵连 20+ 处测试。
     * {@code required=false} 保证测试环境（无该 Bean）仍可构造。
     */
    @Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("serverInternalRestClient")
    private org.springframework.web.client.RestClient serverInternalRestClient;
    @Value("${app.pay.callback-secret:}") private String callbackSecret;

    public RefundService(OrderMapper orderMapper,
                         OrderItemMapper orderItemMapper,
                         RefundMapper refundMapper,
                         PaymentMapper paymentMapper,
                         SettlementQueryPort settlementQueryPort,
                         OrderService orderService,
                         PaymentGatewayResolver gatewayResolver,
                         OutboxService outboxService,
                         StoredValueBalancePort storedValueBalancePort) {
        this(orderMapper, orderItemMapper, refundMapper, paymentMapper, settlementQueryPort,
                orderService, gatewayResolver, outboxService, storedValueBalancePort, null, null);
    }

    @Autowired
    public RefundService(OrderMapper orderMapper,
                         OrderItemMapper orderItemMapper,
                         RefundMapper refundMapper,
                         PaymentMapper paymentMapper,
                         SettlementQueryPort settlementQueryPort,
                         OrderService orderService,
                         PaymentGatewayResolver gatewayResolver,
                         OutboxService outboxService,
                         StoredValueBalancePort storedValueBalancePort,
                         MallStockService mallStockService,
                         MallAfterSaleMapper afterSaleMapper) {
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.refundMapper = refundMapper;
        this.paymentMapper = paymentMapper;
        this.settlementQueryPort = settlementQueryPort;
        this.orderService = orderService;
        this.gatewayResolver = gatewayResolver;
        this.outboxService = outboxService;
        this.storedValueBalancePort = storedValueBalancePort;
        this.mallStockService = mallStockService;
        this.afterSaleMapper = afterSaleMapper;
    }

    /**
     * 售后审核通过后的部分/整笔退款入口。
     *
     * <p>与整单 refund() 分开：售后单已由服务端计算金额，退款单必须携带
     * afterSaleId 与订单实付快照，成功时才能只回补本次数量并计算真实退款比例。
     */
    @Transactional(rollbackFor = Exception.class)
    public Refund refundAfterSale(Order order, MallAfterSale afterSale, String reason) {
        if (order == null || afterSale == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "售后退款参数不完整");
        }
        order = orderService.lockForUpdate(order.getOrderNo());
        if (!"MALL".equalsIgnoreCase(order.getOrderType())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅商城订单支持售后退款");
        }
        if ("PENDING".equalsIgnoreCase(order.getRefundStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单退款处理中，请勿重复申请");
        }
        assertNoUnverifiedFailedRefund(order.getOrderNo());
        LocalDateTime now = LocalDateTime.now();
        Refund refund = new Refund();
        refund.setRefundNo(nextNo());
        refund.setOrderId(order.getId());
        refund.setOrderNo(order.getOrderNo());
        refund.setAfterSaleId(afterSale.getId());
        refund.setAmount(afterSale.getRefundAmount());
        refund.setOriginalAmount(order.getPaidAmount());
        refund.setStatus(STATUS_REFUNDING);
        refund.setDispatchState("READY");
        refund.setReason(reason);
        refund.setApplyTime(now);
        SettlementQueryPort.SettlementStatus settlement = settlementQueryPort.query(order.getId());
        if(OrderService.STATUS_COMPLETED.equals(order.getStatus()) && order.getPromotionSettlementPaid()==null
                && refund.getAmount()<refund.getOriginalAmount() && (settlement==null || !settlement.isHasSettlement())) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"已完成商城订单的原分账快照尚未落地，请等待后再进行部分退款");
        }
        if (settlement != null && settlement.isLegacyInvestorShare()
                && refund.getAmount() < refund.getOriginalAmount()) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "历史商城订单含投资人分账，部分退款需先完成账务核对");
        }
        if (settlement != null && settlement.isHasSettlement()
                && refund.getAmount() < refund.getOriginalAmount()) {
            fillMallRefundShares(new OrderRefundedEvent(), order, afterSale, refund);
        }
        refundMapper.insert(refund);
        orderService.markRefundPending(order);
        prepareRefundIntent(refund);
        scheduleQuickRecheck(refund);
        return refund;
    }

    @Transactional(rollbackFor = Exception.class)
    public OrderDTO refund(String orderNo, String reason) {
        Order order = orderService.lockForUpdate(orderNo);
        validateRefundable(order);
        assertNoUnverifiedFailedRefund(orderNo);

        LocalDateTime now = LocalDateTime.now();
        Refund refund = new Refund();
        refund.setRefundNo(nextNo());
        refund.setOrderId(order.getId());
        refund.setOrderNo(orderNo);
        refund.setAmount(order.getPaidAmount());
        refund.setOriginalAmount(order.getPaidAmount());
        refund.setStatus(STATUS_REFUNDING);
        refund.setDispatchState("READY");
        refund.setReason(reason);
        refund.setApplyTime(now);
        refundMapper.insert(refund);

        // 订单先标记「退款中」，真正的 REFUNDED 等退款成功回调再置
        orderService.markRefundPending(order);

        // 先提交退款意图，快查或定时任务在独立事务领取原退款号后发往渠道。
        prepareRefundIntent(refund);

        // 若受理后仍是 REFUNDING，安排一次延迟主动查询：
        // 微信退款结果通知（refund-notify）可能因域名不可达 / 验签失败而丢失，
        // 届时本地只能等定时兜底（默认 1 分钟）。这里在受理后短延时内主动查一次，
        // 通常 20~40 秒即可把状态推进为 SUCCESS，用户无需盯着「退款中」等待。
        scheduleQuickRecheck(refund);

        return orderService.toDTO(order, loadItems(order.getId()));
    }

    /** 在创建事务固化原支付总额，不执行外部资金动作。 */
    private void prepareRefundIntent(Refund refund) {
        Payment payment = paidPayment(refund.getOrderNo());
        long originalTotal = payment != null && payment.getAmount() != null ? payment.getAmount()
                : refund.getOriginalAmount() != null ? refund.getOriginalAmount() : refund.getAmount();
        if (!java.util.Objects.equals(refund.getOriginalAmount(), originalTotal)) {
            refund.setOriginalAmount(originalTotal);
            Refund amountSnapshot = new Refund();
            amountSnapshot.setId(refund.getId());
            amountSnapshot.setOriginalAmount(originalTotal);
            refundMapper.updateById(amountSnapshot);
        }
    }

    /** 领取独立提交后才允许出款；失租且无法查明的原号保持 UNKNOWN。 */
    public boolean processPendingRefund(String orderNo,String refundNo) {
        RefundService transactionProxy=self==null?this:self.getObject();
        String token=transactionProxy.claimReadyRefund(orderNo,refundNo);
        return token==null?transactionProxy.syncRefundStatus(orderNo,refundNo)
                :transactionProxy.dispatchClaimedRefund(orderNo,refundNo,token);
    }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public String claimReadyRefund(String orderNo,String refundNo) {
        Refund refund=lockRefund(refundNo);
        if(!orderNo.equals(refund.getOrderNo()))throw new BusinessException(ResultCode.BAD_REQUEST,"退款单与原订单不匹配");
        if(!STATUS_REFUNDING.equals(refund.getStatus()) || !"READY".equals(refund.getDispatchState()))return null;
        if(refundMapper.countArchivedConflicts(orderNo)>0)throw new BusinessException(ResultCode.BAD_REQUEST,"历史退款渠道证据冲突，暂停新请求");
        Payment payment=paidPayment(orderNo);
        if(payment==null || PaymentService.isStoredValueChannel(payment.getChannel()))return null;
        if(payment.getAmount()!=null && !payment.getAmount().equals(refund.getOriginalAmount()))throw new BusinessException(ResultCode.BAD_REQUEST,"退款原支付总额变更，待核对");
        PaymentGateway gateway=gatewayResolver.forPayment(payment);
        String detail=refund.getDispatchDetailJson();
        if("YEEPAY".equalsIgnoreCase(gateway.channel()) && detail==null){
            List<Map<String,Object>> plan=loadDivideBackDetail(orderNo,refund,payment.getFundMerchantNo());
            try {detail=JSON.writeValueAsString(plan);}
            catch(Exception ex){throw new IllegalStateException("易宝归集请求明细无法固化",ex);}
        }
        String token=java.util.UUID.randomUUID().toString();
        int attempts=refund.getDispatchAttemptCount()==null?1:refund.getDispatchAttemptCount()+1;
        LocalDateTime started=LocalDateTime.now();
        if(refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                .eq(Refund::getRefundNo,refundNo).eq(Refund::getStatus,STATUS_REFUNDING).eq(Refund::getDispatchState,"READY")
                .set(Refund::getDispatchState,"UNKNOWN").set(Refund::getDispatchToken,token)
                .set(Refund::getDispatchStartedAt,started).set(Refund::getDispatchAttemptCount,attempts)
                .set(Refund::getDispatchDetailJson,detail).set(Refund::getDispatchError,null))!=1)return null;
        refund.setDispatchState("UNKNOWN"); refund.setDispatchToken(token);
        refund.setDispatchStartedAt(started); refund.setDispatchAttemptCount(attempts); refund.setDispatchDetailJson(detail);
        return token;
    }

    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public boolean dispatchClaimedRefund(String orderNo,String refundNo,String token) {
        Refund refund=lockRefund(refundNo);
        if(!orderNo.equals(refund.getOrderNo()) || !STATUS_REFUNDING.equals(refund.getStatus())
                || !"UNKNOWN".equals(refund.getDispatchState()) || !token.equals(refund.getDispatchToken()))return false;
        if(refundMapper.countArchivedConflicts(orderNo)>0)return false;
        Payment payment=paidPayment(orderNo);
        if(payment==null || PaymentService.isStoredValueChannel(payment.getChannel()))return false;
        if(payment.getAmount()!=null && !payment.getAmount().equals(refund.getOriginalAmount()))throw new BusinessException(ResultCode.BAD_REQUEST,"退款原支付总额变更，待核对");
        applyClaimedGateway(refund,payment);
        return STATUS_SUCCESS.equals(refund.getStatus()) || STATUS_FAILED.equals(refund.getStatus());
    }

    private void applyClaimedGateway(Refund refund,Payment payment) {
        long originalTotal=refund.getOriginalAmount();
        PaymentGateway gateway = gatewayResolver.forPayment(payment);
        PaymentGateway.RefundApplyResult result;
        // 归集明细只对易宝有意义：微信没有分账概念，传了反而多余。
        // 分流调用也保持既有测试与微信链路的调用形态不变。
        if ("YEEPAY".equalsIgnoreCase(gateway.channel())) {
            List<Map<String,Object>> divideBackDetail;
            try {divideBackDetail=JSON.readValue(refund.getDispatchDetailJson(),new com.fasterxml.jackson.core.type.TypeReference<List<Map<String,Object>>>(){});}
            catch(Exception ex){throw new IllegalStateException("易宝原退款归集明细缺失或损坏",ex);}
            result = gateway.refund(refund.getOrderNo(), refund.getRefundNo(), refund.getAmount(),
                    originalTotal, refund.getReason(), divideBackDetail);
        } else {
            result = gateway.refund(refund.getOrderNo(), refund.getRefundNo(), refund.getAmount(),
                    originalTotal, refund.getReason());
        }

        boolean accepted=result!=null && result.accepted();
        if(result!=null && result.collectFailed()) {
            reportCollectFailure(refund, result.failReason());
        }
        String error=accepted?null:result==null?"渠道结果未知":result.failReason();
        if(error!=null && error.length()>255)error=error.substring(0,255);
        int changed=refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                .eq(Refund::getRefundNo,refund.getRefundNo()).eq(Refund::getDispatchToken,refund.getDispatchToken())
                .set(Refund::getDispatchToken,null).set(Refund::getDispatchState,accepted?"ACCEPTED":"UNKNOWN")
                .set(Refund::getDispatchError,error).set(accepted && result.thirdRefundNo()!=null,Refund::getThirdRefundNo,result==null?null:result.thirdRefundNo()));
        if(changed!=1)throw new IllegalStateException("退款渠道状态保存失败，保留原请求核查");
        refund.setDispatchToken(null); refund.setDispatchState(accepted?"ACCEPTED":"UNKNOWN"); refund.setDispatchError(error);
        if(accepted && result.thirdRefundNo()!=null)refund.setThirdRefundNo(result.thirdRefundNo());
    }

    /**
     * 上报「退款归集失败」到 server 的对账池。
     *
     * <p><b>为什么必须上报</b>：归集失败意味着易宝无法把已分账的钱从经营者
     * 子商户账户收回，这笔退款实际由<b>平台垫付</b>。若不记录，运营既不知情
     * 也无从向经营者追偿，形成资金损失。
     *
     * <p><b>失败不阻断</b>：上报异常只记 ERROR，不抛出 ——
     * 退款本身仍要推进（用户优先），垫付记录由运营按日志人工补录。
     *
     * <p>用 {@code /internal/**} 而非 MQ：与归集明细查询保持同一链路，
     * 避免为一个低频事件引入新的消息契约。
     */
    private void reportCollectFailure(com.wuling.trade.entity.Refund refund, String failReason) {
        if (serverInternalRestClient == null) {
            log.error("归集失败但无内部调用客户端，垫付未入对账池 refundNo={} amount={} orderNo={}",
                    refund.getRefundNo(), refund.getAmount(), refund.getOrderNo());
            return;
        }
        try {
            java.util.Map<String, Object> body = new java.util.HashMap<>();
            body.put("orderNo", refund.getOrderNo());
            body.put("refundNo", refund.getRefundNo());
            body.put("amountFen", refund.getAmount());
            body.put("failReason", failReason == null ? "归集失败（易宝未返回原因）" : failReason);
            body.put("receivers", java.util.List.of());
            Map<String,Object> response=SignedFundsClient.post(serverInternalRestClient,callbackSecret,"/internal/yeepay/refund/collect-failure",body);
            if(!Boolean.TRUE.equals(response.get("ok")))throw new IllegalStateException("归集失败垫付对账尚未确认");
            log.warn("退款归集失败已入对账池 refundNo={} amount={} orderNo={} reason={}",
                    refund.getRefundNo(), refund.getAmount(), refund.getOrderNo(), failReason);
        } catch (Exception e) {
            // 关键：不能吞掉这个信息。人工补录需要这些字段。
            log.error("归集失败上报异常，需人工补录对账 refundNo={} orderNo={} amount={} reason={} err={}",
                    refund.getRefundNo(), refund.getOrderNo(), refund.getAmount(),
                    failReason, e.getMessage());
        }
    }

    /**
     * 退款结果通知处理：SUCCESS 置成功并完成订单退款与台账冲正；ABNORMAL/CLOSED 置失败。
     *
     * @return true 本次真正推进了状态（首次）；false 已处理过（幂等跳过）
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean onRefundResult(String refundNo, boolean success, String failReason) {
        Refund refund = lockRefund(refundNo);
        // 幂等：终态不重复处理
        if (STATUS_SUCCESS.equals(refund.getStatus()) || STATUS_FAILED.equals(refund.getStatus())) {
            return false;
        }
        if (success) {
            return markSuccess(refund);
        }
        return markFailed(refund, failReason);
    }

    /**
     * 主动查询三方退款状态并推进本地状态（退款兜底扫描专用）。
     *
     * <p>REFUNDING 单查三方真实状态，SUCCESS 推进成功，
     * CLOSED/ABNORMAL 置失败，PROCESSING/查询失败保持 REFUNDING 下轮重试。
     * 已 SUCCESS 的售后退款仅查证本地成功快照、修复全退订单终态，不重放外部副作用。
     *
     * @return true 本次推进了退款或订单状态；false 未推进
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean syncRefundStatus(String orderNo, String refundNo) {
        Refund refund = lockRefund(refundNo);
        if (!orderNo.equals(refund.getOrderNo())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "退款单与原订单不匹配");
        }
        if (STATUS_SUCCESS.equals(refund.getStatus())) return repairAfterSaleOrderProjection(refund);
        Payment payment = paidPayment(orderNo);
        if(payment==null)return false;
        if (payment != null && PaymentService.isStoredValueChannel(payment.getChannel())) {
            if(!STATUS_REFUNDING.equals(refund.getStatus()))return false;
            if(refundMapper.countArchivedConflicts(orderNo)>0)return false;
            Order order=orderMapper.selectById(refund.getOrderId());
            if(order==null)throw new BusinessException(ResultCode.NOT_FOUND,"原订单不存在");
            // 整单保持原业务号；多次部分售后按售后单区分，重试仍复用同一个业务号。
            String businessNo="REFUND:"+refund.getOrderNo()+(refund.getAfterSaleId()==null?"":":AS:"+refund.getAfterSaleId());
            storedValueBalancePort.refund(order.getUserId(),refund.getAmount(),businessNo,order.getStoreSubjectId());
            return markSuccess(refund);
        }
        if(!STATUS_REFUNDING.equals(refund.getStatus()) && !STATUS_FAILED.equals(refund.getStatus()))return false;
        PaymentGateway gateway=gatewayResolver.forPayment(payment);
        Long original=refund.getOriginalAmount()==null?payment.getAmount():refund.getOriginalAmount();
        if(original==null || original<refund.getAmount() || (payment.getAmount()!=null && !original.equals(payment.getAmount())))return false;
        String status = gateway.queryRefundVerifiedAmounts(orderNo,refundNo,refund.getAmount(),original);
        if (status == null) {
            return false;
        }
        boolean failed="CLOSED".equalsIgnoreCase(status) || ("YEEPAY".equalsIgnoreCase(payment.getChannel()) && List.of("FAIL","FAILED").contains(status.toUpperCase(java.util.Locale.ROOT)));
        if(STATUS_FAILED.equals(refund.getStatus())){
            // 迁移前的本地 FAILED 不代表渠道已确定失败；原号查证后才允许新号重试。
            if(failed)refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                    .eq(Refund::getStatus,STATUS_FAILED).set(Refund::getDispatchState,"VERIFIED_FAILED"));
            else if("SUCCESS".equalsIgnoreCase(status))refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                    .eq(Refund::getStatus,STATUS_FAILED).set(Refund::getDispatchError,"历史失败退款渠道已确认成功，需核对原退款及库存台账"));
            return false;
        }
        if ("SUCCESS".equals(status)) {
            return markSuccess(refund);
        }
        if (failed) {
            return markFailed(refund, "原渠道退款状态：" + status);
        }
        // 微信官方支持明确不存在后原号原参数重放；历史及其他未知渠道继续查证，不重新申请。
        if("NOT_FOUND".equals(status) && "WXPAY".equalsIgnoreCase(payment.getChannel()) && "UNKNOWN".equals(refund.getDispatchState())
                && refund.getDispatchStartedAt()!=null && refund.getDispatchStartedAt().isBefore(LocalDateTime.now().minusMinutes(2))){
            refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                    .eq(Refund::getRefundNo,refundNo).eq(Refund::getStatus,STATUS_REFUNDING)
                    .eq(Refund::getDispatchState,"UNKNOWN").set(Refund::getDispatchState,"READY").set(Refund::getDispatchToken,null));
        }else if(!"NOT_FOUND".equalsIgnoreCase(status)){
            refundMapper.update(null,new LambdaUpdateWrapper<Refund>().eq(Refund::getId,refund.getId())
                    .eq(Refund::getStatus,STATUS_REFUNDING).set(Refund::getDispatchState,"ACCEPTED").set(Refund::getDispatchToken,null)
                    .set(Refund::getDispatchError,"ABNORMAL".equalsIgnoreCase(status)?"渠道退款异常，需原号核证；禁止换号重复退款":null));
        }
        return false;
    }

    /** 通知仅唤醒原支付通道查证，未证实金额及原订单身份时不推进终态。 */
    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public void reconcileRefundNotification(String orderNo,String refundNo,String channel) {
        Refund live=refundMapper.selectOne(new LambdaQueryWrapper<Refund>().eq(Refund::getRefundNo,refundNo));
        if(live==null){
            // 只有明确失败的旧号才会归档；迟到通知必须查询旧号自身，绝不能关联至新申请。
            Map<String,Object> history=refundMapper.archivedAttempt(refundNo);
            if(history==null || !orderNo.equals(history.get("order_no")) || !channel.equalsIgnoreCase(String.valueOf(history.get("channel"))))
                throw new BusinessException(ResultCode.BAD_REQUEST,"旧退款通知与原请求记录不一致");
            checkArchivedAttempt(refundNo,history);
            return;
        }
        Refund refund=lockRefund(refundNo);
        Payment payment=paidPayment(refund.getOrderNo());
        if(!refund.getOrderNo().equals(orderNo) || payment==null || !channel.equalsIgnoreCase(payment.getChannel()))
            throw new BusinessException(ResultCode.BAD_REQUEST,"退款通知与原订单或支付通道不一致");
        syncRefundStatus(orderNo,refundNo);
    }

    /** 已归档的原号只查证，不执行退款、不接到新号；漏通知也能低频复核。 */
    @Transactional(rollbackFor=Exception.class,isolation=Isolation.READ_COMMITTED)
    public void recheckArchivedAttempt(String refundNo) {
        Map<String,Object> history=refundMapper.archivedAttempt(refundNo);
        if(history!=null)checkArchivedAttempt(refundNo,history);
    }

    private void checkArchivedAttempt(String refundNo,Map<String,Object> history) {
        String orderNo=(String)history.get("order_no"), channel=(String)history.get("channel");
        orderService.lockForUpdate(orderNo);
        String verified=null;
        try {
            PaymentGateway historical=gatewayResolver.forChannel(channel);
            Object merchant=history.get("payer_merchant_no");
            if(merchant==null || !merchant.equals(historical.fundMerchantNo())){
                log.warn("已归档退款原商户待核证 refundNo={}",refundNo);
            } else {
                verified=historical.queryRefundVerifiedAmounts(orderNo,refundNo,((Number)history.get("amount")).longValue(),((Number)history.get("original_amount")).longValue());
            }
        } catch(RuntimeException failure) {
            log.warn("已归档退款渠道待核证 refundNo={}",refundNo);
        }
        if("SUCCESS".equalsIgnoreCase(verified))refundMapper.markArchivedConflict(refundNo);
        refundMapper.touchArchivedAttempt(refundNo);
    }
    /**
     * 按退款单号主动查询三方退款状态并推进本地状态（后台运维手动触发）。
     *
     * <p>先按退款单号定位退款单，再调 {@link #syncRefundStatus} 查询并推进。
     * 返回查询后的最新状态与是否真正推进，便于运维确认结果。
     */
    public RefundSyncResult syncRefundStatusByRefundNo(String refundNo) {
        Refund refund = refundMapper.selectOne(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getRefundNo, refundNo));
        if (refund == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "退款单不存在：" + refundNo);
        }
        boolean advanced = processPendingRefund(refund.getOrderNo(), refund.getRefundNo());
        Refund latest = refundMapper.selectById(refund.getId());
        return new RefundSyncResult(
                refund.getRefundNo(),
                refund.getOrderNo(),
                latest == null ? refund.getStatus() : latest.getStatus(),
                advanced);
    }


    /**
     * 重新退款：仅退款失败(FAILED)可重试，走同一套下单逻辑。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public OrderDTO retry(Long refundId) {
        Refund snapshot = refundMapper.selectById(refundId);
        if (snapshot == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "退款单不存在");
        }
        // 和售后申请、审核、通知保持同一顺序：订单 → 退款 → 售后。
        Order order = orderService.lockForUpdate(snapshot.getOrderNo());
        Refund refund = refundMapper.selectOne(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getId, refundId).last("for update"));
        if (refund == null) throw new BusinessException(ResultCode.NOT_FOUND, "退款单不存在");
        if (!STATUS_FAILED.equals(refund.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅退款失败的单据可重新退款");
        }
        Payment originalPayment=paidPayment(order.getOrderNo());
        if(originalPayment!=null && !PaymentService.isStoredValueChannel(originalPayment.getChannel())
                && !"MOCK".equalsIgnoreCase(originalPayment.getChannel()) && !"VERIFIED_FAILED".equals(refund.getDispatchState())) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"原渠道退款终态未核实，请先查原号");
        }
        if(refundMapper.countArchivedConflicts(refund.getOrderNo())>0)throw new BusinessException(ResultCode.BAD_REQUEST,"历史退款渠道证据冲突，暂停重试");
        List<Refund> occupiedRefunds = refund.getAfterSaleId() == null ? List.of()
                : refundMapper.selectList(new LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, order.getId())
                        .in(Refund::getStatus, STATUS_REFUNDING, STATUS_SUCCESS).last("for update"));
        MallAfterSale afterSale = refund.getAfterSaleId() == null ? null
                : afterSaleMapper.selectOne(new LambdaQueryWrapper<MallAfterSale>()
                        .eq(MallAfterSale::getId, refund.getAfterSaleId()).last("for update"));
        if (refund.getAfterSaleId() != null) {
            if (afterSale == null) {
                throw new BusinessException(ResultCode.NOT_FOUND, "关联售后单不存在");
            }
            if (!"FAILED".equals(afterSale.getStatus())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "仅退款失败的售后单可重试");
            }
            validateAfterSaleRetry(order, refund, afterSale, occupiedRefunds);
            SettlementQueryPort.SettlementStatus settlement = settlementQueryPort.query(order.getId());
            if(OrderService.STATUS_COMPLETED.equals(order.getStatus()) && order.getPromotionSettlementPaid()==null && refund.getOriginalAmount()!=null
                    && refund.getAmount()<refund.getOriginalAmount() && (settlement==null || !settlement.isHasSettlement())) {
                throw new BusinessException(ResultCode.BAD_REQUEST,"原已完成商城订单的分账快照尚未落地");
            }
            if (settlement != null && settlement.isLegacyInvestorShare()
                    && refund.getOriginalAmount() != null && refund.getAmount() < refund.getOriginalAmount()) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "历史商城订单含投资人分账，部分退款需先完成账务核对");
            }
        } else {
            validateRefundable(order);
        }

        // 只有原FAILED记录的抢占者可以生成新通道退款；并发请求失败即回滚。
        if(originalPayment!=null && !PaymentService.isStoredValueChannel(originalPayment.getChannel()) && !"MOCK".equalsIgnoreCase(originalPayment.getChannel())
                && refundMapper.archiveVerifiedAttempt(refund.getId(),refund.getRefundNo(),originalPayment.getChannel(),originalPayment.getFundMerchantNo())!=1)
            throw new IllegalStateException("原失败退款请求未能归档");
        String nextRefundNo = nextNo();
        LocalDateTime applyTime = LocalDateTime.now();
        int claimed = refundMapper.update(null, new LambdaUpdateWrapper<Refund>()
                .eq(Refund::getId, refund.getId())
                .eq(Refund::getRefundNo, refund.getRefundNo())
                .eq(Refund::getStatus, STATUS_FAILED)
                .set(Refund::getRefundNo, nextRefundNo)
                .set(Refund::getStatus, STATUS_REFUNDING)
                .set(Refund::getApplyTime, applyTime)
                .set(Refund::getThirdRefundNo, null).set(Refund::getDispatchState,"READY")
                .set(Refund::getDispatchToken,null).set(Refund::getDispatchStartedAt,null).set(Refund::getDispatchAttemptCount,0)
                .set(Refund::getDispatchDetailJson,null).set(Refund::getDispatchError,null));
        if (claimed != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "退款已在处理中，请勿重复重试");
        }
        // 售后重试复用原退款记录，保留afterSaleId与originalAmount。
        refund.setRefundNo(nextRefundNo);
        refund.setStatus(STATUS_REFUNDING);
        refund.setApplyTime(applyTime);
        refund.setThirdRefundNo(null);
        refund.setDispatchState("READY"); refund.setDispatchToken(null); refund.setDispatchStartedAt(null);
        refund.setDispatchAttemptCount(0); refund.setDispatchDetailJson(null); refund.setDispatchError(null);

        if (afterSale != null) {
            MallAfterSale patch = new MallAfterSale();
            patch.setId(afterSale.getId());
            patch.setStatus("REFUNDING");
            afterSaleMapper.updateById(patch);
            afterSale.setStatus("REFUNDING");
        }
        orderService.markRefundPending(order);

        prepareRefundIntent(refund);
        scheduleQuickRecheck(refund);
        return orderService.toDTO(order, loadItems(order.getId()));
    }

    /** 当前读保证参与外层REPEATABLE_READ事务时也不会沿用等锁前的额度快照。 */
    private void validateAfterSaleRetry(Order order, Refund refund, MallAfterSale afterSale,
                                       List<Refund> occupiedRefunds) {
        if (afterSale.getReturnReceivedTime() == null
                || !org.springframework.util.StringUtils.hasText(afterSale.getReturnTrackingNo())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "请先确认收到退货，再重试退款");
        }
        if (!"MALL".equalsIgnoreCase(order.getOrderType())
                || !List.of(OrderService.STATUS_SHIPPED, OrderService.STATUS_COMPLETED).contains(order.getStatus())
                || "PENDING".equalsIgnoreCase(order.getRefundStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单当前状态不支持重试售后退款");
        }
        if (!order.getId().equals(afterSale.getOrderId())
                || !java.util.Objects.equals(refund.getAmount(), afterSale.getRefundAmount())
                || refund.getAmount() == null || refund.getAmount() <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "售后退款与原订单不一致");
        }
        List<MallAfterSale> occupied = afterSaleMapper.selectList(new LambdaQueryWrapper<MallAfterSale>()
                .eq(MallAfterSale::getOrderId, order.getId())
                .in(MallAfterSale::getStatus, "PENDING", "RETURN_SHIPPED", "RETURN_RECEIVED", "APPROVED", "REFUNDING", "SUCCESS")
                .last("for update"));
        Map<Long, Integer> used = new LinkedHashMap<>();
        for (MallAfterSale other : occupied) {
            if (afterSale.getId().equals(other.getId())) continue;
            if (List.of("PENDING", "RETURN_SHIPPED", "RETURN_RECEIVED", "APPROVED", "REFUNDING").contains(other.getStatus())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "该订单已有其他处理中的售后申请");
            }
            quantities(other).forEach((id, quantity) -> used.merge(id, quantity, Math::addExact));
        }
        Map<Long, OrderItem> originals = new LinkedHashMap<>();
        for (OrderItem item : loadItems(order.getId())) originals.put(item.getId(), item);
        for (Map.Entry<Long, Integer> requested : quantities(afterSale).entrySet()) {
            OrderItem item = originals.get(requested.getKey());
            int total = item == null || item.getQuantity() == null ? 0 : item.getQuantity();
            if (item == null || !order.getId().equals(item.getOrderId())
                    || requested.getValue() > Math.max(0, total - used.getOrDefault(item.getId(), 0))) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "原售后数量已被其他售后占用，不能重试");
            }
        }
        Payment payment = paidPayment(order.getOrderNo());
        long originalTotal = payment != null && payment.getAmount() != null ? payment.getAmount()
                : refund.getOriginalAmount() != null ? refund.getOriginalAmount() : order.getPaidAmount();
        long occupiedAmount = 0L;
        for (Refund other : occupiedRefunds) {
            if (!refund.getId().equals(other.getId()) && other.getAmount() != null) {
                occupiedAmount = Math.addExact(occupiedAmount, other.getAmount());
            }
        }
        if (originalTotal <= 0 || refund.getAmount() > originalTotal - occupiedAmount) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单剩余可退金额不足，不能重试原售后");
        }
    }

    private Map<Long, Integer> quantities(MallAfterSale afterSale) {
        try {
            var items = JSON.readTree(afterSale.getItems() == null ? "[]" : afterSale.getItems());
            if (!items.isArray() || items.isEmpty()) throw new IllegalArgumentException();
            Map<Long, Integer> quantities = new LinkedHashMap<>();
            for (var item : items) {
                long id = item.path("orderItemId").asLong(0);
                int quantity = item.path("quantity").asInt(0);
                if (id <= 0 || quantity <= 0) throw new IllegalArgumentException();
                quantities.merge(id, quantity, Math::addExact);
            }
            return quantities;
        } catch (Exception e) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "售后商品快照损坏，不能重试退款");
        }
    }

    private Refund lockRefund(String refundNo) {
        Refund snapshot = refundMapper.selectOne(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getRefundNo, refundNo));
        if (snapshot == null) throw new BusinessException(ResultCode.NOT_FOUND, "退款单不存在：" + refundNo);
        orderService.lockForUpdate(snapshot.getOrderNo());
        Refund current = refundMapper.selectOne(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getRefundNo, refundNo).last("for update"));
        if (current == null) throw new BusinessException(ResultCode.NOT_FOUND, "退款单不存在：" + refundNo);
        return current;
    }

    /**
     * 受理退款后安排一次「延迟主动查询」。
     *
     * <p><b>为什么需要它</b>：退款到账由微信异步完成，本地状态依赖回调推进；
     * 回调未送达时只能等定时兜底（间隔 1 分钟），用户会看到「退款中」滞留。
     * 本方法在受理后的短延时窗口内主动查询一次，把常见情况（微信已退款成功）
     * 的感知延迟从「分钟级」压到「几十秒级」。
     *
     * <p><b>安全边界</b>：
     * <ul>
     *   <li>查询失败 / 仍未终态时静默忽略，状态保持不变，由定时兜底继续接管；</li>
     *   <li>与定时兜底共用 {@link #syncRefundStatus}，其内部 {@link #onRefundResult}
     *       对终态退款单幂等跳过，因此重复查询不会重复冲正台账；</li>
     *   <li>查询在下单事务提交后异步执行，不占用/不延长原事务与行锁；</li>
     *   <li>mock 通道 {@code queryRefund} 返回 null，本方法自然跳过。</li>
     * </ul>
     */
    private void scheduleQuickRecheck(Refund refund) {
        if (!quickRecheckEnabled) {
            return;
        }
        if (!STATUS_REFUNDING.equals(refund.getStatus())) {
            // 已经持久化终态时无需再查。
            return;
        }
        Runnable schedule = () -> java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(Math.max(0, quickRecheckDelayMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                self.getObject().processPendingRefund(refund.getOrderNo(), refund.getRefundNo());
            } catch (Exception e) {
                // 主动查询失败不是异常路径：定时兜底会继续重试
                log.warn("退款受理后即时重查失败 refundNo={} err={}", refund.getRefundNo(), e.getMessage());
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { schedule.run(); }
            });
        }
    }

    private boolean markSuccess(Refund refund) {
        if (!advance(refund, STATUS_SUCCESS, null)) return false;
        Order order = orderService.lockForUpdate(refund.getOrderNo());
        MallAfterSale afterSale = refund.getAfterSaleId() == null
                ? null : afterSaleMapper.selectById(refund.getAfterSaleId());
        boolean fullRefund = true;
        Map<Long, Integer> restoredMap = Map.of();
        if (afterSale != null) {
            // 同步储值退款进入这里时售后仍为 PENDING；先在本地事务内置成功，
            // 再查累计数量，才能把此前成功售后与本次合并。后续失败会整体回滚。
            MallAfterSale afterSalePatch = new MallAfterSale();
            afterSalePatch.setId(afterSale.getId());
            afterSalePatch.setStatus("SUCCESS");
            afterSalePatch.setCompleteTime(LocalDateTime.now());
            afterSaleMapper.updateById(afterSalePatch);
            afterSale.setStatus("SUCCESS");
            afterSale.setCompleteTime(afterSalePatch.getCompleteTime());
            restoredMap = mallStockService == null
                    ? Map.of() : mallStockService.restoreForAfterSale(order, afterSale);
            List<OrderItem> orderItems = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                    .eq(OrderItem::getOrderId, order.getId()));
            Map<Long, Integer> restored = restoredMap;
            fullRefund = orderItems.stream().allMatch(item -> restored.getOrDefault(item.getId(), 0)
                    >= (item.getQuantity() == null ? 0 : item.getQuantity()));
        } else if (order != null && "MALL".equalsIgnoreCase(order.getOrderType())
                && mallStockService != null) {
            mallStockService.restoreForRefund(order);
        }

        if (order != null) {
            if (afterSale != null) {
                List<OrderItem> orderItems = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, order.getId()));
                int total = orderItems.stream().mapToInt(item -> item.getQuantity() == null ? 0 : item.getQuantity()).sum();
                Map<Long, Integer> restored = restoredMap;
                int refunded = orderItems.stream().mapToInt(item -> restored.getOrDefault(item.getId(), 0)).sum();
                orderService.markAfterSaleRefunded(order, fullRefund ? total : refunded, total);
            } else {
                orderService.markRefunded(order);
            }
            boolean promotionReceipt = order.getPromotionSettlementPaid() != null;
            SettlementQueryPort.SettlementStatus settlementStatus = promotionReceipt ? null : settlementQueryPort.query(order.getId());
            if (promotionReceipt || settlementStatus != null && settlementStatus.isHasSettlement()) {
                OrderRefundedEvent event = new OrderRefundedEvent();
                event.setOrderId(order.getId());
                event.setOrderNo(order.getOrderNo());
                event.setRefundAmount(refund.getAmount());
                event.setRefundNo(refund.getRefundNo());
                event.setRefundRatio(refundRatio(refund));
                if (afterSale != null && refund.getAmount() != null && refund.getOriginalAmount() != null
                        && (refund.getAmount() < refund.getOriginalAmount() || order.getPromotionSnapshot() != null)
                        && (promotionReceipt || !settlementStatus.isLegacyInvestorShare())) {
                    fillMallRefundShares(event, order, afterSale, refund);
                }
                outboxService.enqueue(
                        "ORDER", order.getOrderNo(), "ORDER_REFUNDED",
                        MqConstants.FINANCE_REVERSE_ROUTING_KEY, order.getOrderNo(), event);
            }
            if (order.getCouponId() != null && fullRefund) {
                CouponEvent event = new CouponEvent();
                event.setAction(CouponEvent.ACTION_RESTORE_REFUND);
                event.setUserId(order.getUserId());
                event.setUserCouponId(order.getCouponId());
                event.setOrderNo(order.getOrderNo());
                outboxService.enqueue(
                        "ORDER", order.getOrderNo(), "COUPON_RESTORE_REFUND",
                        MqConstants.COUPON_EVENT_ROUTING_KEY, order.getOrderNo(), event);
            }
        }
        return true;
    }

    /** 原成功退款查证：仅修复历史售后累计遗漏的订单终态，不重放任何外部副作用。 */
    private boolean repairAfterSaleOrderProjection(Refund refund) {
        if (refund.getAfterSaleId() == null || afterSaleMapper == null) return false;
        Order order = orderService.lockForUpdate(refund.getOrderNo());
        if (!java.util.Objects.equals(order.getId(), refund.getOrderId())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "退款单与原订单不匹配");
        }
        if (!"MALL".equalsIgnoreCase(order.getOrderType())) return false;
        MallAfterSale requested = afterSaleMapper.selectById(refund.getAfterSaleId());
        validateProjectionAfterSale(order, refund, requested);
        if (!STATUS_SUCCESS.equals(requested.getStatus())
                || (!OrderService.STATUS_SHIPPED.equals(order.getStatus())
                && !OrderService.STATUS_COMPLETED.equals(order.getStatus()))) return false;

        Payment payment = paidPayment(order.getOrderNo());
        if (payment == null || payment.getAmount() == null || payment.getAmount() <= 0
                || (payment.getOrderId() != null && !order.getId().equals(payment.getOrderId()))) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "原支付记录不可查证");
        }
        long originalAmount = payment.getAmount();
        List<OrderItem> orderItems = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                .eq(OrderItem::getOrderId, order.getId()));
        Map<Long, Integer> originalQuantities = new LinkedHashMap<>();
        for (OrderItem item : orderItems) {
            originalQuantities.put(item.getId(), item.getQuantity() == null ? 0 : item.getQuantity());
        }
        Map<Long, Integer> refundedQuantities = new LinkedHashMap<>();
        java.util.Set<Long> countedAfterSales = new java.util.HashSet<>();
        long refundedAmount = 0;
        for (Refund completed : refundMapper.selectList(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getOrderId, order.getId()).eq(Refund::getStatus, STATUS_SUCCESS))) {
            if (!java.util.Objects.equals(order.getId(), completed.getOrderId())
                    || !order.getOrderNo().equals(completed.getOrderNo())
                    || completed.getAmount() == null || completed.getAmount() <= 0
                    || completed.getAmount() > originalAmount - refundedAmount) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "成功退款金额与原订单不一致");
            }
            refundedAmount += completed.getAmount();
            if (completed.getAfterSaleId() == null) continue;
            MallAfterSale afterSale = afterSaleMapper.selectById(completed.getAfterSaleId());
            validateProjectionAfterSale(order, completed, afterSale);
            if (!STATUS_SUCCESS.equals(afterSale.getStatus())) continue;
            if (!countedAfterSales.add(afterSale.getId())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "同一售后存在重复成功退款");
            }
            for (Map.Entry<Long, Integer> entry : quantities(afterSale).entrySet()) {
                int previous = refundedQuantities.getOrDefault(entry.getKey(), 0);
                if (entry.getValue() > originalQuantities.getOrDefault(entry.getKey(), 0) - previous) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "成功售后数量超过原订单");
                }
                refundedQuantities.put(entry.getKey(), previous + entry.getValue());
            }
        }
        boolean full = !orderItems.isEmpty() && orderItems.stream().allMatch(item ->
                refundedQuantities.getOrDefault(item.getId(), 0).equals(originalQuantities.get(item.getId())));
        if (!full || refundedAmount != originalAmount) return false;
        int total = orderItems.stream().mapToInt(item -> originalQuantities.get(item.getId())).sum();
        return orderService.markAfterSaleRefunded(order, total, total);
    }

    private void validateProjectionAfterSale(Order order, Refund refund, MallAfterSale afterSale) {
        if (afterSale == null || !java.util.Objects.equals(order.getId(), afterSale.getOrderId())
                || !order.getOrderNo().equals(afterSale.getOrderNo())
                || !java.util.Objects.equals(afterSale.getRefundId(), refund.getId())
                || !java.util.Objects.equals(afterSale.getRefundAmount(), refund.getAmount())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "售后退款快照与原订单不匹配");
        }
    }

    private void fillMallRefundShares(OrderRefundedEvent event, Order order,
                                      MallAfterSale afterSale, Refund refund) {
        if (order.getPromotionSnapshot() != null) {
            fillPromotionRefundShares(event, order, afterSale, refund);
            return;
        }
        Map<Long, Integer> returned = quantities(afterSale);
        Map<Long, Long> subjects = new LinkedHashMap<>();
        long supplierOriginal = 0L;
        long leaderOriginal = 0L;
        long commissionOriginal = 0L;
        long supplierRefund = 0L;
        long leaderRefund = 0L;
        long commissionRefund = 0L;
        long refundCheck = 0L;
        List<OrderItem> items=loadItems(order.getId());
        Map<Long,Integer> included=settlementIncludedQuantities(order,items);
        for (OrderItem item : items) {
            int originalQty = (item.getQuantity()==null?0:item.getQuantity())-included.getOrDefault(item.getId(),0);
            int refundQty = returned.containsKey(item.getId()) ? returned.remove(item.getId()) : 0;
            if (refundQty < 0 || refundQty > originalQty) {
                throw new IllegalStateException("退货数量与订单快照不一致 itemId=" + item.getId());
            }
            long cost = item.getCostPrice() == null ? 0L : item.getCostPrice();
            long leader = order.getLeaderSubjectId() == null || item.getDistributionCommission() == null
                    ? 0L : item.getDistributionCommission();
            long commission = item.getPlatformCommission() == null ? 0L : item.getPlatformCommission();
            supplierOriginal += cost * originalQty;
            leaderOriginal += leader * originalQty;
            commissionOriginal += commission * originalQty;
            if (refundQty == 0) continue;
            if (item.getSupplierSubjectId() == null) {
                throw new IllegalStateException("退货商品缺少供应商主体 itemId=" + item.getId());
            }
            subjects.merge(item.getSupplierSubjectId(), cost * refundQty, Long::sum);
            supplierRefund += cost * refundQty;
            leaderRefund += leader * refundQty;
            commissionRefund += commission * refundQty;
            refundCheck += (item.getUnitPrice() == null ? 0L : item.getUnitPrice()) * refundQty;
        }
        if (!returned.isEmpty() || refundCheck != refund.getAmount()) {
            throw new IllegalStateException("退货明细与退款金额不一致 refundNo=" + refund.getRefundNo());
        }
        if (leaderRefund != 0L) {
            if (order.getLeaderSubjectId() == null) {
                throw new IllegalStateException("退货商品缺少团长主体 refundNo=" + refund.getRefundNo());
            }
            subjects.merge(order.getLeaderSubjectId(), leaderRefund, Long::sum);
        }
        long platformOriginal = (order.getFundingSettlementPaid()==null?order.getPaidAmount():order.getFundingSettlementPaid()) - supplierOriginal - leaderOriginal;
        long platformRefund = refund.getAmount() - supplierRefund - leaderRefund;
        if (platformOriginal < 0L) commissionRefund = 0L;
        long bookedCommissionOriginal = platformOriginal < 0L ? 0L : commissionOriginal;
        event.setSubjectRefundAmounts(subjects);
        event.setPlatformCommissionRefund(commissionRefund);
        event.setPlatformBonusRefund(platformRefund - commissionRefund);
        event.setPlatformCommissionOriginal(bookedCommissionOriginal);
        event.setPlatformBonusOriginal(platformOriginal - bookedCommissionOriginal);
    }

    /** 完成前已入净额快照的售后按冻结退款号扣减原数量，不使用可能复用的退款记录 ID。 */
    private Map<Long,Integer> settlementIncludedQuantities(Order order,List<OrderItem> items){
        Map<Long,Integer> included=new LinkedHashMap<>();
        if(order.getFundingSettlementPaid()==null)return included;
        long total=0;
        for(Refund previous:refundMapper.selectList(new LambdaQueryWrapper<Refund>().eq(Refund::getOrderId,order.getId())
                .eq(Refund::getStatus,STATUS_SUCCESS))) {
            if(orderMapper.isSettlementIncludedRefund(order.getId(),previous.getRefundNo())==0)continue;
            MallAfterSale sale=previous.getAfterSaleId()==null?null:afterSaleMapper.selectById(previous.getAfterSaleId());
            validateProjectionAfterSale(order,previous,sale);
            if(!STATUS_SUCCESS.equals(sale.getStatus()))throw new IllegalStateException("完成前已冻结退款售后状态不一致");
            var quantities=quantities(sale);
            long amount=0;
            for(OrderItem item:items){
                Integer count=quantities.remove(item.getId());
                if(count==null)continue;
                int next=Math.addExact(included.getOrDefault(item.getId(),0),count);
                if(item.getQuantity()==null || next>item.getQuantity() || item.getUnitPrice()==null)
                    throw new IllegalStateException("完成前已退款商品数量或金额无效");
                included.put(item.getId(),next);
                amount=Math.addExact(amount,Math.multiplyExact(item.getUnitPrice(),(long)count));
            }
            if(!quantities.isEmpty() || previous.getAmount()==null || amount!=previous.getAmount())
                throw new IllegalStateException("完成前退款业务号金额与被冻结商品数量不一致");
            total=Math.addExact(total,amount);
        }
        if(order.getPaidAmount()==null || total!=Math.subtractExact(order.getPaidAmount(),order.getFundingSettlementPaid()))
            throw new IllegalStateException("已完成退款与原净额结算快照不一致");
        return included;
    }

    private void fillPromotionRefundShares(OrderRefundedEvent event, Order order, MallAfterSale afterSale, Refund refund) {
        MallPromotionSnapshot snapshot;
        try {
            snapshot = JSON.readValue(order.getPromotionSnapshot(), MallPromotionSnapshot.class);
        } catch (Exception e) {
            throw new IllegalStateException("商城归属快照无效", e);
        }
        List<OrderItem> items = loadItems(order.getId());
        long originalPaid = order.getPromotionSettlementPaid() == null ? order.getPaidAmount() : order.getPromotionSettlementPaid();
        long originalCost = order.getPromotionSettlementCost() == null ? items.stream().mapToLong(i -> i.getCostPrice() * i.getQuantity()).sum() : order.getPromotionSettlementCost();
        long originalCommission = order.getPromotionCommission() == null ? 0L : order.getPromotionCommission();
        long originalRegion = order.getPromotionRegionReward() == null ? 0L : order.getPromotionRegionReward();
        long priorPaid = originalPaid;
        long priorCost = originalCost;
        long priorCommission = originalCommission;
        long priorRegion = originalRegion;
        Map<String, JsonNode> priorEvents = null;
        for (Refund previous : refundMapper.selectList(new LambdaQueryWrapper<Refund>()
                .eq(Refund::getOrderId, order.getId()).eq(Refund::getStatus, STATUS_SUCCESS)
                .last("for update"))) {
            if (java.util.Objects.equals(previous.getRefundNo(), refund.getRefundNo())) continue;
            if(order.getFundingSettlementPaid()!=null){
                if(orderMapper.isSettlementIncludedRefund(order.getId(),previous.getRefundNo())>0)continue;
            }else if (order.getPromotionSettlementRefundMaxId() != null && previous.getId() <= order.getPromotionSettlementRefundMaxId()) continue;
            if (previous.getAfterSaleId() == null) throw new IllegalStateException("商城整单已退款");
            MallAfterSale previousSale = afterSaleMapper.selectById(previous.getAfterSaleId());
            Map<Long, Long> costs = promotionReturnCosts(items, previousSale, previous.getAmount());
            priorPaid -= previous.getAmount();
            priorCost -= costs.values().stream().mapToLong(Long::longValue).sum();
            // 失败售后重试会复用退款 ID；同一秒的成功时间也无法可靠复原实际顺序。
            // 与退款成功事务一起持久化的原出站事件是实际分佣冲正金额的凭证。
            if (priorEvents == null) priorEvents = promotionRefundEvents(order);
            JsonNode previousEvent = priorEvents.get(previous.getRefundNo());
            if (previousEvent == null || !order.getOrderNo().equals(previousEvent.path("orderNo").asText())
                    || previousEvent.path("orderId").asLong(-1) != order.getId()
                    || previousEvent.path("refundAmount").asLong(-1) != previous.getAmount()) {
                throw new IllegalStateException("原退款冲正事件缺失或与退款单不一致 refundNo=" + previous.getRefundNo());
            }
            long previousCommission = previousEvent.path("promotionCommissionRefund").asLong(-1);
            long previousRegion = previousEvent.path("promotionRegionRefund").asLong(-1);
            if (previousCommission < 0 || previousCommission > priorCommission || previousRegion < 0 || previousRegion > priorRegion) {
                throw new IllegalStateException("原退款分佣冲正金额不一致 refundNo=" + previous.getRefundNo());
            }
            priorCommission -= previousCommission;
            priorRegion -= previousRegion;
        }
        Map<Long, Long> costs = promotionReturnCosts(items, afterSale, refund.getAmount());
        long returnedCost = costs.values().stream().mapToLong(Long::longValue).sum();
        MallPromotionMath.Allocation target = MallPromotionMath.remaining(originalPaid, originalCommission,
                originalRegion, priorPaid - refund.getAmount(), priorCost - returnedCost, snapshot.platformMinBps());
        long commissionRefund = priorCommission - Math.min(priorCommission, target.commission());
        long regionRefund = priorRegion - Math.min(priorRegion, target.region());
        if (commissionRefund + regionRefund > 0L) {
            costs.merge(snapshot.ownerSubjectId(), commissionRefund + regionRefund, Math::addExact);
        }
        event.setSubjectRefundAmounts(costs);
        event.setPlatformCommissionOriginal(0L);
        event.setPlatformCommissionRefund(0L);
        event.setPlatformBonusOriginal(originalPaid - originalCost - originalCommission - originalRegion);
        event.setPlatformBonusRefund(refund.getAmount() - returnedCost - commissionRefund - regionRefund);
        event.setPromotionCommissionRefund(commissionRefund);
        event.setPromotionRegionRefund(regionRefund);
    }

    private Map<String, JsonNode> promotionRefundEvents(Order order) {
        Map<String, JsonNode> events = new LinkedHashMap<>();
        for (String payload : refundMapper.refundEventPayloads(order.getOrderNo(), MqConstants.FINANCE_REVERSE_ROUTING_KEY)) {
            JsonNode event;
            try {
                event = JSON.readTree(payload);
            } catch (Exception e) {
                throw new IllegalStateException("原退款冲正出站事件无法解析", e);
            }
            String refundNo = event.path("refundNo").asText("");
            if (refundNo.isBlank()) throw new IllegalStateException("原退款冲正出站事件缺少退款号");
            JsonNode existing = events.putIfAbsent(refundNo, event);
            if (existing != null && !existing.equals(event)) {
                throw new IllegalStateException("同一退款单存在冲突的原出站事件 refundNo=" + refundNo);
            }
        }
        return events;
    }

    private Map<Long, Long> promotionReturnCosts(List<OrderItem> items, MallAfterSale sale, long refundAmount) {
        Map<Long, Integer> returned = quantities(sale);
        Map<Long, Long> costs = new LinkedHashMap<>();
        long amount = 0L;
        for (OrderItem item : items) {
            Integer qty = returned.remove(item.getId());
            if (qty == null) continue;
            if (qty <= 0 || qty > item.getQuantity() || item.getSupplierSubjectId() == null) {
                throw new IllegalStateException("退款商品快照不完整");
            }
            costs.merge(item.getSupplierSubjectId(), item.getCostPrice() * qty, Math::addExact);
            amount += item.getUnitPrice() * qty;
        }
        if (!returned.isEmpty() || amount != refundAmount) throw new IllegalStateException("退款商品金额不一致");
        return costs;
    }

    private int refundRatio(Refund refund) {
        long original = refund.getOriginalAmount() == null ? 0L : refund.getOriginalAmount();
        if (original <= 0L) return 10000;
        long ratio = Math.round(refund.getAmount() * 10000.0 / original);
        return (int) Math.max(1L, Math.min(10000L, ratio));
    }

    void markSuccessForTest(Refund refund) {
        markSuccess(refund);
    }

    private boolean markFailed(Refund refund, String failReason) {
        if (!advance(refund, STATUS_FAILED, failReason)) return false;
        Order order = orderService.lockForUpdate(refund.getOrderNo());

        if (refund.getAfterSaleId() != null) {
            MallAfterSale afterSale = afterSaleMapper.selectById(refund.getAfterSaleId());
            if (afterSale != null) {
                MallAfterSale afterSalePatch = new MallAfterSale();
                afterSalePatch.setId(afterSale.getId());
                afterSalePatch.setStatus("FAILED");
                afterSaleMapper.updateById(afterSalePatch);
            }
        }
        if (order != null) {
            if (refund.getAfterSaleId() != null) {
                orderService.markAfterSaleRefundFailed(order);
            } else {
                orderService.markRefundFailed(order);
            }
        }
        return true;
    }

    /** 先条件推进再执行副作用，过期回调或并发落败者不会重复回补与冲正。 */
    private boolean advance(Refund refund, String status, String failReason) {
        LambdaUpdateWrapper<Refund> update = new LambdaUpdateWrapper<Refund>()
                .eq(Refund::getId, refund.getId())
                .eq(Refund::getRefundNo, refund.getRefundNo())
                .eq(Refund::getStatus, STATUS_REFUNDING)
                .set(Refund::getStatus, status).set(Refund::getDispatchToken,null)
                .set(Refund::getDispatchState,STATUS_SUCCESS.equals(status)?"TERMINAL":"VERIFIED_FAILED");
        if (STATUS_SUCCESS.equals(status)) update.set(Refund::getCompleteTime, LocalDateTime.now());
        if (failReason != null && !failReason.isBlank()) {
            update.set(Refund::getReason, failReason.substring(0, Math.min(failReason.length(), 255)));
        }
        if (refundMapper.update(null, update) == 0) return false;
        refund.setStatus(status);
        return true;
    }

    /**
     * 从 server 获取退款归集明细。
     *
     * <p><b>为什么需要请求 server</b>：归集明细依赖 {@code settlement_record}
     * 的分账进度与 {@code yeepay_divide_detail_no}，属 finance 域数据。
     * trade-service 不持有这些表，通过内部接口索取可避免反向依赖。
     *
     * <p>原分账证明未核实则保留退款意图等待归集凭证，不自动从平台垫付。
     */
    @SuppressWarnings("unchecked")
    private java.util.List<java.util.Map<String, Object>> loadDivideBackDetail(
            String orderNo, com.wuling.trade.entity.Refund refund,String merchantNo) {
        try {
            org.springframework.web.client.RestClient client = serverInternalRestClient;
            if (client == null) {
                throw new IllegalStateException("退款归集接口不可用");
            }
            java.util.Map<String, Object> body = new java.util.HashMap<>();
            body.put("orderId", refund.getOrderId());
            body.put("refundAmountFen", refund.getAmount());
            body.put("refundRatio", null);
            body.put("refundNo", refund.getRefundNo());
            body.put("merchantNo",merchantNo);
            if (refund.getAfterSaleId() != null) {
                Order original = orderMapper.selectById(refund.getOrderId());
                SettlementQueryPort.SettlementStatus settled=original==null?null:settlementQueryPort.query(original.getId());
                if (original != null && (original.getPromotionSettlementPaid()!=null || settled!=null && settled.isHasSettlement())) {
                    OrderRefundedEvent allocation = new OrderRefundedEvent();
                    fillMallRefundShares(allocation, original, afterSaleMapper.selectById(refund.getAfterSaleId()), refund);
                    Map<String,Long> subjectAmounts=new LinkedHashMap<>();
                    allocation.getSubjectRefundAmounts().forEach((subject,amount)->subjectAmounts.put(String.valueOf(subject),amount));
                    body.put("subjectRefundAmounts",subjectAmounts);
                    body.put("platformRefundAmount",Math.addExact(allocation.getPlatformCommissionRefund(),allocation.getPlatformBonusRefund()));
                }
            }
            java.util.Map<String, Object> response = SignedFundsClient.post(client,callbackSecret,"/internal/yeepay/refund/divide-back-detail",body);
            if(response==null || !Boolean.TRUE.equals(response.get("verified")))throw new IllegalStateException("原渠道退款归集明细未核实");
            Object detail = response.get("detail");
            if (detail instanceof java.util.List<?> list) {
                return (java.util.List<java.util.Map<String, Object>>) list;
            }
            throw new IllegalStateException("退款归集响应格式不完整");
        } catch (Exception e) {
            log.warn("获取退款归集明细失败，保留退款中 orderNo={} err={}",
                    orderNo, e.getMessage());
            throw new IllegalStateException("原退款归集资金待核证",e);
        }
    }

    private Payment paidPayment(String orderNo) {
        try {
            return paymentMapper.selectOne(new LambdaQueryWrapper<Payment>().eq(Payment::getOrderNo,orderNo)
                    .in(Payment::getStandardStatus,"PAID","REFUNDING","REFUNDED")
                    .and(query->query.eq(Payment::getBizType,Payment.BIZ_ORDER).or().isNull(Payment::getBizType)).last("for update"));
        } catch(org.apache.ibatis.exceptions.TooManyResultsException ambiguous){
            throw new BusinessException(ResultCode.BAD_REQUEST,"原订单有多笔已支付记录，待原交易资金核证");
        }
    }

    void markFailedForTest(Refund refund, String failReason) {
        markFailed(refund, failReason);
    }

    private void validateRefundable(Order order) {
        if ("MALL".equalsIgnoreCase(order.getOrderType())) {
            if (!OrderService.STATUS_PAID.equals(order.getStatus())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "商城订单仅支持发货前整单退款");
            }
        } else if (!OrderService.STATUS_PAID.equals(order.getStatus())
                && !OrderService.STATUS_COMPLETED.equals(order.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单状态不可退款: " + order.getStatus());
        }
        if ("PENDING".equalsIgnoreCase(order.getRefundStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单退款处理中，请勿重复申请");
        }
    }

    private void assertNoUnverifiedFailedRefund(String orderNo) {
        if(refundMapper.countArchivedConflicts(orderNo)>0)throw new BusinessException(ResultCode.BAD_REQUEST,"历史退款渠道证据冲突，暂停新增退款");
        List<Refund> failed=refundMapper.selectList(new LambdaQueryWrapper<Refund>().eq(Refund::getOrderNo,orderNo)
                .eq(Refund::getStatus,STATUS_FAILED).last("for update"));
        if(failed!=null && failed.stream().anyMatch(r->STATUS_FAILED.equals(r.getStatus()) && !"VERIFIED_FAILED".equals(r.getDispatchState())))
            throw new BusinessException(ResultCode.BAD_REQUEST,"历史失败退款尚未核实渠道终态，请先查原退款号");
    }
    private List<OrderItem> loadItems(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                .eq(OrderItem::getOrderId, orderId));
    }

    private String nextNo() {
        return "RF" + System.currentTimeMillis() % 100000000L
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }
    /**
     * 退款状态主动同步结果（后台运维入口返回）。
     *
     * @param refundNo 商户退款单号
     * @param orderNo  原商户订单号
     * @param status   查询并推进后的最新退款单状态（REFUNDING/SUCCESS/FAILED）
     * @param advanced 本次是否真正推进了状态（首次从 REFUNDING 变为终态）
     */
    public record RefundSyncResult(String refundNo, String orderNo, String status, boolean advanced) {
    }
}
