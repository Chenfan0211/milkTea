package com.wuling.trade.pay.promotion;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import com.wuling.trade.port.UserQueryPort;
import com.wuling.trade.service.PaymentGateway;
import com.wuling.trade.service.PaymentGatewayResolver;
import com.wuling.trade.service.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import com.wuling.common.security.InternalFundsSigner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.util.*;

@Service
public class PromotionPaymentService {
    private static final Logger log = LoggerFactory.getLogger(PromotionPaymentService.class);
    private static final Set<String> MONEY_STATES = Set.of("PAID","REFUNDING","REFUNDED");
    private static final Set<String> ORDER_STATES = Set.of("UNPAID","PAID","REFUNDING","REFUNDED","CANCELLED");
    private static final Set<String> REFUND_FINAL_FAILURE = Set.of("CLOSED","FAILED","FAIL","ABNORMAL");
    private final PaymentMapper payments;
    private final PaymentGatewayResolver gateways;
    private final UserQueryPort users;
    private final RestClient server;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private String callbackSecret;
    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { callbackSecret=secret; }

    public PromotionPaymentService(PaymentMapper payments, PaymentGatewayResolver gateways, UserQueryPort users,
                                   @Qualifier("serverInternalRestClient") RestClient server, JdbcTemplate jdbc,
                                   PlatformTransactionManager transactionManager) {
        this.payments=payments;
        this.gateways=gateways;
        this.users=users;
        this.server=server;
        this.jdbc=jdbc;
        transactions=new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public static boolean isOrder(String orderNo) {
        return orderNo!=null && orderNo.startsWith("PR") && !isRefund(orderNo);
    }

    public static boolean isRefund(String refundNo) {
        return refundNo!=null && refundNo.startsWith("PRR");
    }

    public WxPayPrepayResult prepay(String orderNo,long userId) {
        return prepay(orderNo, userId, null);
    }

    public WxPayPrepayResult prepay(String orderNo, long userId, String clientIp) {
        Map<String,Object> order=ownedOrder(orderNo,userId);
        if(!"UNPAID".equals(order.get("payStatus"))) throw bad("等级订单不可重复支付");
        String openid=users.findOpenid(userId);
        if(!present(openid)) throw bad("未获取到微信支付标识，请重新登录");
        String channel=gateways.activeCollectChannel();
        // The stable payment row must be committed before ANY network prepay request. If
        // the gateway accepted a timed out request, cancel/callback can still find it.
        transactions.executeWithoutResult(tx -> {
            Payment prior=payment(orderNo,false);
            if(prior==null) {
                if("MOCK".equalsIgnoreCase(channel)) throw bad("当前收款通道不支持真实等级支付");
                insertPayment(orderNo,amount(order),channel,openid,"PAYING","PENDING");
            }
            Payment p=payment(orderNo,true);
            validatePayment(p,order);
            if(!"PAYING".equals(p.getStandardStatus())) throw bad("等级支付状态不可预支付");
            if(!present(p.getFundMerchantNo())) {
                PaymentGateway.PaymentQueryResult proof=gateways.forPayment(p).queryOrder(orderNo);
                validateQuery(p,orderNo,proof);
                updatePayment(p);
            }
        });
        return transactions.execute(tx -> {
            Payment p=payment(orderNo,true);
            Map<String,Object> current=ownedOrder(orderNo,userId);
            validatePayment(p,current);
            if(!"PAYING".equals(p.getStandardStatus()) || !"UNPAID".equals(current.get("payStatus")))
                throw bad("等级支付状态不可预支付");
            if(!Objects.equals(openid,p.getPayerOpenid())) throw bad("付款身份与原支付记录不一致");
            PaymentGateway gateway=gateways.forPayment(p);
            PaymentGateway.PaymentQueryResult queried=gateway.queryOrder(orderNo);
            if (queried!=null) validateQuery(p,orderNo,queried);
            if(queried!=null && "SUCCESS".equalsIgnoreCase(queried.tradeState())) {
                validateQuery(p,orderNo,queried);
                paidLocked(p,current,queried.transactionId(),queried.totalAmount());
                return null;
            }
            if(queried!=null && "CLOSED".equalsIgnoreCase(queried.tradeState()))
                throw bad("原支付订单已关单，请取消后重新开通");
            WxPayPrepayResult result=PaymentService.prepayWithIp(gateway,orderNo,amount(current),openid,
                    "商城推广等级开通",LocalDateTime.now().plusMinutes(15),clientIp);
            if(result==null || result.getParams()==null || !present(result.getParams().getTimeStamp())
                    || !present(result.getParams().getNonceStr()) || !present(result.getParams().getPackageValue())
                    || !present(result.getParams().getPaySign()) || !present(result.getParams().getSignType()))
                throw bad("当前收款通道无法生成真实支付参数");
            p.setPrepayId(result.getPrepayId());
            updatePayment(p);
            return result;
        });
    }

    private void insertPayment(String orderNo,long amount,String channel,String openid,String status,String thirdStatus) {
        String merchant="PAYING".equals(status)?gateways.forChannel(channel).fundMerchantNo():null;
        if ("PAYING".equals(status) && !present(merchant)) throw bad("等级支付原收款商编未配置");
        jdbc.update("INSERT IGNORE INTO payment(payment_no,order_no,biz_type,biz_no,amount,channel,third_status,standard_status,payer_openid,fund_merchant_no) "
                        +"VALUES(?,?,'PROMOTION',?,?,?,?,?,?,?)",
                "PRPAY-"+orderNo,orderNo,orderNo,amount,channel,thirdStatus,status,openid,merchant);
    }

    @Transactional(rollbackFor = Exception.class)
    public void paid(String orderNo,String transactionId,Long callbackAmount,String expectedChannel) {
        Payment p=payment(orderNo,true);
        if(p==null || !p.getChannel().equalsIgnoreCase(Objects.toString(expectedChannel,"")) || !Objects.equals(p.getAmount(),callbackAmount)) throw bad("等级支付回调通道或金额不一致");
        var query=gateways.forPayment(p).queryOrder(orderNo);
        validateQuery(p,orderNo,query);
        if(!"SUCCESS".equalsIgnoreCase(query.tradeState()) || !Objects.equals(transactionId,query.transactionId())) throw bad("等级支付原交易尚未核证");
        paidLocked(p,order(orderNo),transactionId,callbackAmount);
    }

    @Transactional(rollbackFor = Exception.class)
    public void paid(String orderNo,String transactionId,Long callbackAmount,String expectedChannel,String actualMerchant) {
        Payment p=payment(orderNo,true);
        if(p==null || !p.getChannel().equalsIgnoreCase(Objects.toString(expectedChannel,"")))
            throw bad("等级支付回调通道与原支付记录不一致");
        if(!Objects.equals(p.getAmount(),callbackAmount) || !present(transactionId)) throw bad("等级支付回调原金额或交易号不一致");
        recordFundMerchant(p,actualMerchant);
        paidLocked(p,order(orderNo),transactionId,callbackAmount);
    }

    private void paidLocked(Payment p,Map<String,Object> order,String transactionId,Long callbackAmount) {
        validatePayment(p,order);
        if(!present(transactionId) || callbackAmount==null || callbackAmount<=0
                || !callbackAmount.equals(p.getAmount()) || !present(p.getFundMerchantNo())) throw bad("等级支付回调金额、原商编或流水与原支付记录不一致");
        if(p.getTransactionId()!=null && !transactionId.equals(p.getTransactionId()))
            throw bad("等级订单出现不同支付流水");
        var applied=transition(p.getOrderNo(),"paid",Map.of("transactionId",transactionId,"amount",callbackAmount,"channel",p.getChannel()));
        if(!MONEY_STATES.contains(applied.get("payStatus")) || !transactionId.equals(applied.get("transactionId")))
            throw bad("等级订单支付结果尚未确认");
        // A verified callback also repairs local state after a previous partial commit.
        switch (String.valueOf(applied.get("payStatus"))) {
            case "REFUNDING" -> {p.setStandardStatus("REFUNDING");p.setThirdStatus("SUCCESS");}
            case "REFUNDED" -> {p.setStandardStatus("REFUNDED");p.setThirdStatus("REFUND");}
            default -> {
                if (!List.of("REFUNDED","REFUNDING").contains(p.getStandardStatus())) {
                    p.setStandardStatus("PAID");
                    p.setThirdStatus("SUCCESS");
                }
            }
        }
        p.setTransactionId(transactionId);
        p.setCallbackTime(LocalDateTime.now());
        updatePayment(p);
    }

    /** The amountless payment callback is a trigger to verify the original gateway transaction. */
    @Transactional(rollbackFor = Exception.class)
    public void paidFromGateway(String orderNo,String transactionId,String channel) {
        Payment p=payment(orderNo,true);
        if(p==null || !p.getChannel().equalsIgnoreCase(Objects.toString(channel,""))) throw bad("等级支付通道不一致");
        PaymentGateway.PaymentQueryResult query=gateways.forPayment(p).queryOrder(orderNo);
        validateQuery(p,orderNo,query);
        if(!"SUCCESS".equalsIgnoreCase(query.tradeState()) || !present(transactionId)
                || !Objects.equals(transactionId,query.transactionId())) throw bad("等级支付查单未确认成功");
        paidLocked(p,order(orderNo),transactionId,query.totalAmount());
    }

    private void validateQuery(Payment p,String orderNo,PaymentGateway.PaymentQueryResult query) {
        if(query==null || !orderNo.equals(query.outTradeNo()) || !"CNY".equalsIgnoreCase(query.currency())
                || !Objects.equals(p.getAmount(),query.totalAmount())
                || (present(query.payerOpenid()) && !Objects.equals(query.payerOpenid(),p.getPayerOpenid()))
                || !present(query.mchId()) || !query.mchId().equals(gateways.forChannel(p.getChannel()).fundMerchantNo()))
            throw bad("等级订单查单身份或金额未核实");
        recordFundMerchant(p,query.mchId());
    }

    private void recordFundMerchant(Payment payment,String merchant) {
        if (!present(merchant) || present(payment.getFundMerchantNo()) && !merchant.equals(payment.getFundMerchantNo())) throw bad("等级支付原收款商编不一致或未核证");
        payment.setFundMerchantNo(merchant);
    }

    private PaymentGateway verifiedRefundGateway(Payment p) {
        PaymentGateway gateway=gateways.forPayment(p);
        if (!present(p.getFundMerchantNo())) {
            var query=gateway.queryOrder(p.getOrderNo());
            validateQuery(p,p.getOrderNo(),query);
            if (!present(p.getTransactionId()) || !p.getTransactionId().equals(query.transactionId())) throw bad("历史等级支付原交易商编待核证");
            updatePayment(p);
        }
        return gateway;
    }

    public Map<String,Object> cancel(String orderNo,long userId) {
        var initial=ownedOrder(orderNo,userId);
        if(!"UNPAID".equals(initial.get("payStatus"))) return initial;
        // A sentinel payment row reserves the same stable payment number before touching
        // the remote grade order, so a concurrent prepay cannot leave unseen gateway money.
        transactions.executeWithoutResult(tx -> {
            if(payment(orderNo,false)==null) insertPayment(orderNo,amount(initial),gateways.activeCollectChannel(),null,
                    "CLOSED","CLOSED");
            Payment p=payment(orderNo,true);
            var current=ownedOrder(orderNo,userId);
            validatePayment(p,current);
            if(!"UNPAID".equals(current.get("payStatus")) || MONEY_STATES.contains(p.getStandardStatus())
                    || "CLOSED".equals(p.getStandardStatus())) return;
            PaymentGateway gateway=gateways.forPayment(p);
            PaymentGateway.PaymentQueryResult queried=gateway.queryOrder(orderNo);
            validateQuery(p,orderNo,queried);
            String status=Objects.toString(queried.tradeState(),"").toUpperCase(Locale.ROOT);
            if("SUCCESS".equals(status)) {
                paidLocked(p,current,queried.transactionId(),queried.totalAmount());
                return;
            }
            if(!List.of("NOTPAY","CLOSED","REVOKED","PAYERROR").contains(status)
                    || (!"CLOSED".equals(status) && !gateway.closeOrder(orderNo)))
                throw bad("支付通道尚未确认关单，请稍后再试");
            p.setStandardStatus("CLOSED");
            p.setThirdStatus("CLOSED");
            updatePayment(p);
        });
        // Local confirmed closure has committed. If the server is unavailable, retry
        // can finish cancellation without re-opening or issuing another prepay.
        return transactions.execute(tx -> {
            Payment p=payment(orderNo,true);
            var current=ownedOrder(orderNo,userId);
            if(!"UNPAID".equals(current.get("payStatus"))) return current;
            if(p==null || !"CLOSED".equals(p.getStandardStatus()))
                throw bad("等级订单支付状态待核实");
            Map<String,Object> cancelled=transition(orderNo,"cancel",Map.of());
            if(!"CANCELLED".equals(cancelled.get("payStatus"))) throw bad("等级订单取消结果待核实");
            return cancelled;
        });
    }

    public Map<String,Object> refund(String orderNo,long userId,String reason) {
        String normalized=present(reason)?reason.trim():"等级购买退款";
        if(normalized.length()>255) throw bad("退款原因不能超过255字");
        // Commit stable refundNo before remote reservation or gateway submission.
        String refundNo=transactions.execute(tx -> reserveRefund(orderNo,userId,normalized));
        if(refundNo==null) throw bad("等级退款单创建失败");
        return processRefund(refundNo);
    }

    private String reserveRefund(String orderNo,long userId,String reason) {
        var order=ownedOrder(orderNo,userId);
        Payment p=payment(orderNo,true);
        validatePayment(p,order);
        List<Map<String,Object>> recent=jdbc.queryForList("SELECT * FROM promotion_purchase_refund WHERE order_no=? "
                +"ORDER BY create_time DESC,refund_no DESC LIMIT 1",orderNo);
        if(!recent.isEmpty() && !"FAILED".equals(recent.get(0).get("status")))
            return (String)recent.get(0).get("refund_no");
        String remoteStatus=(String)order.get("payStatus");
        if(List.of("REFUNDING","REFUNDED").contains(remoteStatus)) {
            // A prior service version may have reserved remotely then lost its local
            // transaction. Rebuild with exactly that refund number, not a new attempt.
            String refundNo=Objects.toString(order.get("refundNo"),"");
            if(!isRefund(refundNo)) throw bad("原等级退款号无法确认");
            jdbc.update("INSERT IGNORE INTO promotion_purchase_refund(refund_no,order_no,amount,status,reason) VALUES(?,?,?,'READY',?)",
                    refundNo,orderNo,amount(order),reason);
            jdbc.update("UPDATE promotion_purchase_refund SET status='READY' WHERE refund_no=? AND status='FAILED'",refundNo);
            if("REFUNDED".equals(remoteStatus)) completeLocalRefund(new RefundContext(p,refundRow(refundNo,true)),true);
            else{
                p.setStandardStatus("REFUNDING");
                updatePayment(p);
            }
            return refundNo;
        }
        if(!Boolean.TRUE.equals(order.get("refundable")) || !"PAID".equals(p.getStandardStatus()))
            throw bad("当前等级订单不可退款");
        String refundNo="PRR"+UUID.randomUUID().toString().replace("-","").substring(0,25).toUpperCase(Locale.ROOT);
        jdbc.update("INSERT INTO promotion_purchase_refund(refund_no,order_no,amount,status,reason) VALUES(?,?,?,'RESERVED',?)",
                refundNo,orderNo,amount(order),reason);
        p.setStandardStatus("REFUNDING");
        updatePayment(p);
        return refundNo;
    }

    private Map<String,Object> processRefund(String refundNo) {
        boolean prepared=Boolean.TRUE.equals(transactions.execute(tx -> prepareRefund(refundNo)));
        return transactions.execute(tx->advanceRefund(refundNo,prepared));
    }

    /**
     * First reserve the original domain order, and commit READY locally. No gateway
     * submission is made while status is RESERVED; a clear remote refusal can therefore
     * release a reservation even on recovery after a process restart.
     */
    private boolean prepareRefund(String refundNo) {
        RefundContext context=lockRefund(refundNo);
        Payment p=context.payment();
        Map<String,Object> row=context.refund();
        if(!"RESERVED".equals(row.get("status"))) return false;
        String orderNo=p.getOrderNo();
        long amount=amount(row);
        Map<String,Object> original=order(orderNo);
        validatePayment(p,original);
        if(amount!=amount(original)) throw bad("等级退款金额与原订单不一致");
        if("REFUNDED".equals(original.get("payStatus")) && refundNo.equals(original.get("refundNo"))) {
            completeLocalRefund(context,true);
            return false;
        }
        try {
            var remote=transition(orderNo,"refunding",Map.of("refundNo",refundNo,"amount",amount));
            if(!"REFUNDING".equals(remote.get("payStatus")) || !refundNo.equals(remote.get("refundNo")))
                throw bad("等级退款申请状态尚未确认");
        } catch(ServiceRejected error) {
            if(error.code==ResultCode.BAD_REQUEST && "PAID".equals(original.get("payStatus"))) {
                completeLocalRefund(context,false);
                return false;
            }
            touchRefund(refundNo);
            log.warn("等级退款远端保留待核实 refundNo={}",refundNo);
            return false;
        } catch(RuntimeException error) {
            touchRefund(refundNo);
            log.warn("等级退款远端预约结果未知 refundNo={}",refundNo);
            return false;
        }
        setRefundState(refundNo,"READY");
        return true;
    }

    private Map<String,Object> advanceRefund(String refundNo,boolean preparedNow) {
        RefundContext context=lockRefund(refundNo);
        Payment p=context.payment();
        Map<String,Object> row=context.refund();
        if(isRefundTerminal(row)||"RESERVED".equals(row.get("status")))return view(row);
        String orderNo=p.getOrderNo();
        long amount=amount(row);
        Map<String,Object> original=order(orderNo);
        validatePayment(p,original);
        if(amount!=amount(original)) throw bad("等级退款金额与原订单不一致");
        PaymentGateway gateway=verifiedRefundGateway(p);
        if("REFUNDED".equals(original.get("payStatus")) && refundNo.equals(original.get("refundNo"))) {
            // 领域状态可能领先本地支付回执；仅真实渠道原退款号成功才完成本地退款凭证。
            if ("SUCCESS".equals(refundGatewayStatus(gateway,orderNo,refundNo,amount))) completeLocalRefund(context,true);
            else setRefundState(refundNo,"REFUNDING");
            return view(refundRow(refundNo,false));
        }
        if(!"REFUNDING".equals(original.get("payStatus")) || !refundNo.equals(original.get("refundNo")))
            throw bad("等级退款申请尚未核实，不能向支付通道提交");
        String queried=refundGatewayStatus(gateway,orderNo,refundNo,amount);
        if(isFinalStatus(queried)) {
            finishRefund(context,"SUCCESS".equals(queried));
            return view(refundRow(refundNo,false));
        }
        if(queried!=null || "REFUNDING".equals(row.get("status"))) {
            setRefundState(refundNo,"REFUNDING");
            return view(refundRow(refundNo,false));
        }
        try {
            PaymentGateway.RefundApplyResult result=gateway.refund(orderNo,refundNo,amount,p.getAmount(),(String)row.get("reason"));
            if(result!=null && !result.accepted() && !result.unknown() && preparedNow && "READY".equals(row.get("status"))) {
                finishRefund(context,false);
                return view(refundRow(refundNo,false));
            }
            // Once accepted, only query; after an unknown submission, replay the exact
            // same merchant refund number. A later rejection alone is insufficient.
            setRefundState(refundNo,result!=null&&result.accepted()?"REFUNDING":"UNKNOWN");
        } catch(RuntimeException error) {
            setRefundState(refundNo,"UNKNOWN");
            log.warn("等级退款请求结果待查证 orderNo={} refundNo={}",orderNo,refundNo);
        }
        return view(refundRow(refundNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public void refundResultVerified(String orderNo,String refundNo,Long refundAmount,Long originalAmount,
                                     String expectedChannel,boolean success) {
        refundResultVerified(orderNo,refundNo,refundAmount,originalAmount,expectedChannel,null,success);
    }

    @Transactional(rollbackFor = Exception.class)
    public void refundResultVerified(String orderNo,String refundNo,Long refundAmount,Long originalAmount,
                                     String expectedChannel,String actualMerchant,boolean success) {
        RefundContext context=lockRefund(refundNo);
        Payment p=context.payment();
        if(!p.getOrderNo().equals(orderNo) || !p.getChannel().equalsIgnoreCase(Objects.toString(expectedChannel,""))
                || !Objects.equals(p.getAmount(),originalAmount) || !Objects.equals(amount(context.refund()),refundAmount))
            throw bad("等级退款通知订单、通道或金额不一致");
        if (!present(actualMerchant) || !present(p.getFundMerchantNo())) {checkRefundGateway(context);return;}
        if (!actualMerchant.equals(p.getFundMerchantNo())) throw bad("等级退款回调原商编不一致");
        finishRefund(context,success);
    }

    @Transactional(rollbackFor = Exception.class)
    public void refundResultFromGateway(String orderNo,String refundNo,String expectedChannel) {
        RefundContext context=lockRefund(refundNo);
        if((present(orderNo) && !Objects.equals(orderNo,context.payment().getOrderNo()))
                || !context.payment().getChannel().equalsIgnoreCase(Objects.toString(expectedChannel,"")))
            throw bad("等级退款回调与原退款订单不一致");
        checkRefundGateway(context);
    }

    /** Compatibility entry is a query trigger, never trusts a bare successful/failed boolean. */
    @Transactional(rollbackFor = Exception.class)
    public void refundResult(String refundNo,boolean ignoredSuccess) {
        checkRefundGateway(lockRefund(refundNo));
    }

    private void checkRefundGateway(RefundContext context) {
        if("SUCCESS".equals(context.refund().get("status"))) return;
        Payment p=context.payment();
        String refundNo=(String)context.refund().get("refund_no");
        String status=refundGatewayStatus(verifiedRefundGateway(p),p.getOrderNo(),refundNo,amount(context.refund()));
        if(isFinalStatus(status)) finishRefund(context,"SUCCESS".equals(status));
    }

    @Scheduled(cron="${app.promotion.refund-reconcile-cron:30 */1 * * * ?}")
    public void reconcileRefunds() {
        for(String refundNo:jdbc.queryForList("SELECT refund_no FROM promotion_purchase_refund "
                +"WHERE status IN ('RESERVED','READY','UNKNOWN','REFUNDING') AND update_time<? ORDER BY update_time LIMIT 100",
                String.class,LocalDateTime.now().minusMinutes(1))) {
            try {
                processRefund(refundNo);
            } catch(RuntimeException failure) {
                log.warn("等级退款查单待重试 refundNo={}",refundNo);
                touchRefund(refundNo);
            }
        }
    }

    private record RefundContext(Payment payment,Map<String,Object> refund) {}

    private RefundContext lockRefund(String refundNo) {
        Map<String,Object> seen=refundRow(refundNo,false);
        Payment p=payment((String)seen.get("order_no"),true);
        if(p==null) throw bad("缺少等级退款原支付记录");
        Map<String,Object> locked=refundRow(refundNo,true);
        if(!p.getOrderNo().equals(locked.get("order_no")) || !Objects.equals(p.getAmount(),amount(locked)))
            throw bad("等级退款与原支付金额不一致");
        return new RefundContext(p,locked);
    }

    private void finishRefund(RefundContext context,boolean success) {
        Payment p=context.payment();
        Map<String,Object> row=context.refund();
        if("SUCCESS".equals(row.get("status")) || (!success && "FAILED".equals(row.get("status")))) return;
        String refundNo=(String)row.get("refund_no");
        var remote=order(p.getOrderNo());
        validatePayment(p,remote);
        if(success) {
            if(!"REFUNDED".equals(remote.get("payStatus")) || !refundNo.equals(remote.get("refundNo"))) {
                remote=transition(p.getOrderNo(),"refunded",Map.of("refundNo",refundNo,"amount",amount(row)));
                if(!"REFUNDED".equals(remote.get("payStatus")) || !refundNo.equals(remote.get("refundNo")))
                    throw bad("等级退款完成状态待确认");
            }
        }else{
            remote=transition(p.getOrderNo(),"refund-failed",Map.of("refundNo",refundNo));
            if(!"PAID".equals(remote.get("payStatus")) && !"REFUNDED".equals(remote.get("payStatus")))
                throw bad("等级退款失败状态待确认");
        }
        completeLocalRefund(context,success);
    }

    private void completeLocalRefund(RefundContext context,boolean success) {
        Payment p=context.payment();
        if(success) {
            p.setStandardStatus("REFUNDED");
            p.setThirdStatus("REFUND");
        }else if(!"REFUNDED".equals(p.getStandardStatus())){
            p.setStandardStatus("PAID");
            p.setThirdStatus("SUCCESS");
        }
        updatePayment(p);
        jdbc.update("UPDATE promotion_purchase_refund SET status=? WHERE refund_no=?",success?"SUCCESS":"FAILED",
                context.refund().get("refund_no"));
    }

    private void setRefundState(String refundNo,String status) {
        jdbc.update("UPDATE promotion_purchase_refund SET status=?,update_time=NOW() WHERE refund_no=?",status,refundNo);
    }

    private void touchRefund(String refundNo) {
        jdbc.update("UPDATE promotion_purchase_refund SET update_time=NOW() WHERE refund_no=?",refundNo);
    }

    private String refundGatewayStatus(PaymentGateway gateway,String orderNo,String refundNo,long amount) {
        try {
            String state=gateway.queryRefundVerifiedAmount(orderNo,refundNo,amount);
            return present(state)?state.toUpperCase(Locale.ROOT):null;
        }catch(RuntimeException ex){
            log.warn("等级退款状态查询待重试 orderNo={} refundNo={}",orderNo,refundNo);
            return null;
        }
    }

    private static boolean isFinalStatus(String status) {
        return status!=null && ("SUCCESS".equals(status)||REFUND_FINAL_FAILURE.contains(status));
    }

    private static boolean isRefundTerminal(Map<String,Object> row) {
        return List.of("SUCCESS","FAILED").contains(row.get("status"));
    }

    private Map<String,Object> refundRow(String refundNo,boolean lock) {
        if(!isRefund(refundNo)) throw bad("无效等级退款号");
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM promotion_purchase_refund WHERE refund_no=?"
                +(lock?" FOR UPDATE":""),refundNo);
        if(rows.isEmpty()) throw bad("等级退款单不存在");
        return rows.get(0);
    }

    private Payment payment(String orderNo,boolean lock) {
        return payments.selectOne(new LambdaQueryWrapper<Payment>().eq(Payment::getBizType,Payment.BIZ_PROMOTION)
                .eq(Payment::getOrderNo,orderNo).last(lock?"limit 1 for update":"limit 1"));
    }

    private void validatePayment(Payment p,Map<String,Object> order) {
        if(p==null || !Objects.equals(p.getOrderNo(),order.get("orderNo"))
                || !Objects.equals(p.getAmount(),amount(order)) || !"PROMOTION".equals(p.getBizType()))
            throw bad("等级支付记录与原订单不一致");
    }

    private void updatePayment(Payment p) {
        if(payments.updateById(p)!=1) throw new IllegalStateException("等级支付状态未持久化");
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> order(String orderNo) {
        if(!isOrder(orderNo))throw bad("无效等级订单号");
        String path="/internal/promotion/orders/"+orderNo;
        var proof=InternalFundsSigner.sign(callbackSecret,path,Map.of());
        Map<String,Object> response=server.get().uri("/internal/promotion/orders/{orderNo}",orderNo)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp()).header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature()).retrieve().body(Map.class);
        return checkedOrder(orderNo,verifiedDomainResponse(path,proof,response));
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> transition(String orderNo,String action,Map<String,Object> payload) {
        String path="/internal/promotion/orders/"+orderNo+"/"+action;
        var proof=InternalFundsSigner.sign(callbackSecret,path,payload);
        Map<String,Object> body=server.post().uri("/internal/promotion/orders/{orderNo}/{action}",orderNo,action)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp()).header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature()).body(payload).retrieve().body(Map.class);
        return checkedOrder(orderNo,verifiedDomainResponse(path,proof,body));
    }

    private Map<String,Object> verifiedDomainResponse(String path,InternalFundsSigner.Proof proof,Map<String,Object> response) {
        if(!InternalFundsSigner.verifyResponse(callbackSecret,path,proof.signature(),response)) throw bad("等级订单内部响应未通过资金认证");
        var verified=new LinkedHashMap<>(response);
        verified.remove(InternalFundsSigner.RESPONSE_TIMESTAMP);verified.remove(InternalFundsSigner.RESPONSE_SIGNATURE);
        return verified;
    }

    private Map<String,Object> checkedOrder(String orderNo,Map<String,Object> body) {
        if(body!=null && body.get("code") instanceof Number code && code.intValue()!=0)
            throw new ServiceRejected(code.intValue());
        if(body==null || !orderNo.equals(body.get("orderNo")) || !(body.get("userId") instanceof Number)
                || !(body.get("amount") instanceof Number number) || number.longValue()<=0
                || !ORDER_STATES.contains(Objects.toString(body.get("payStatus"),"")))
            throw bad("等级订单响应未通过业务校验");
        return body;
    }

    private static final class ServiceRejected extends RuntimeException {
        private final int code;
        private ServiceRejected(int code){super("等级订单服务拒绝操作");this.code=code;}
    }

    private Map<String,Object> ownedOrder(String orderNo,long userId) {
        Map<String,Object> order=order(orderNo);
        if(((Number)order.get("userId")).longValue()!=userId)
            throw new BusinessException(ResultCode.FORBIDDEN,"无权操作该等级订单");
        return order;
    }

    private static long amount(Map<String,Object> order){return ((Number)order.get("amount")).longValue();}
    private static boolean present(String text){return text!=null&&!text.isBlank();}
    private static BusinessException bad(String msg){return new BusinessException(ResultCode.BAD_REQUEST,msg);}
    private static Map<String,Object> view(Map<String,Object> row){
        return Map.of("refundNo",row.get("refund_no"),"orderNo",row.get("order_no"),"amount",row.get("amount"),
                "status",List.of("RESERVED","READY","UNKNOWN").contains(row.get("status"))?"REFUNDING":row.get("status"));
    }
}
