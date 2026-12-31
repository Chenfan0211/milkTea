package com.wuling.trade.service;

import com.wechat.pay.java.service.payments.jsapi.JsapiServiceExtension;
import com.wechat.pay.java.service.refund.RefundService;
import com.wechat.pay.java.service.refund.model.AmountReq;
import com.wechat.pay.java.service.refund.model.CreateRequest;
import com.wechat.pay.java.service.refund.model.QueryByOutRefundNoRequest;
import com.wechat.pay.java.service.refund.model.Refund;
import com.wechat.pay.java.service.payments.jsapi.model.Amount;
import com.wechat.pay.java.service.payments.jsapi.model.Payer;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.jsapi.model.QueryOrderByOutTradeNoRequest;
import com.wechat.pay.java.service.payments.jsapi.model.CloseOrderRequest;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayWithRequestPaymentResponse;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.trade.pay.wxpay.WxPayParams;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import com.wuling.trade.pay.wxpay.WxPayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 微信支付通道实现（第 14 期支付接入）。
 *
 * <p><b>当前状态：代码已就绪，但默认不生效。</b>
 * 本类由 {@code app.pay.channel=wxpay} 条件装配。
 * 默认 {@code mock} 通道下本 Bean 不会创建，
 * 因此不会读取证书、不会向微信发起任何请求。
 * 待域名备案完成、https 回调地址可用后，仅需切换配置即可启用。
 *
 * <p><b>为什么用官方 SDK 的 {@code JsapiServiceExtension}</b>：
 * 它一次性完成「统一下单 + 小程序二次签名」，直接返回
 * {@code timeStamp/nonceStr/package/signType/paySign}。
 * 自己拼装这五个字段需要正确处理签名串的换行与末尾换行，
 * 出错表现为「收银台唤起失败」，且难以定位，故交给官方实现。
 *
 * <p><b>金额口径</b>：微信以「分」为单位，项目内部也是「分」，
 * 因此此处<b>不做任何单位换算</b>，直接透传 {@code amountFen}。
 */
@Component
@ConditionalOnProperty(name = "app.pay.wxpay.channel", havingValue = "wxpay")
public class WechatPayGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(WechatPayGateway.class);

    /** 微信侧商品描述最大长度 */
    private static final int MAX_DESCRIPTION_LENGTH = 127;

    private final WxPayProperties properties;
    private final JsapiServiceExtension jsapiService;
    private final RefundService refundService;

    public WechatPayGateway(WxPayProperties properties, JsapiServiceExtension jsapiService, RefundService refundService) {
        this.properties = properties;
        this.jsapiService = jsapiService;
        this.refundService = refundService;
    }

    @Override
    public String channel() {
        return "WXPAY";
    }

    @Override
    public String fundMerchantNo() { return properties.getMchId(); }

    /**
     * 旧接口：微信支付没有「仅返回交易号」的语义，故不支持。
     *
     * <p>刻意抛异常而非返回假单号：静默返回占位串会让上游以为下单成功，
     * 掩盖真实的通道选型错误。
     */
    @Override
    public String prepay(String orderNo, long amount) {
        throw new BusinessException(ResultCode.BAD_REQUEST,
                "微信支付通道不支持该调用方式，请使用小程序支付接口");
    }

    @Override
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description) {
        return prepayForMiniApp(orderNo, amountFen, payerOpenid, description, null);
    }

    @Override
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description,
                                              LocalDateTime expireTime) {
        if (!StringUtils.hasText(payerOpenid)) {
            // 不静默降级：缺 openid 说明用户登录态异常，下单必然被微信拒绝
            throw new BusinessException(ResultCode.UNAUTHORIZED, "登录状态异常，请重新登录后再支付");
        }
        if (amountFen <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "支付金额必须大于 0");
        }

        PrepayRequest request = new PrepayRequest();
        request.setAppid(properties.getAppId());
        request.setMchid(properties.getMchId());
        request.setDescription(buildDescription(description));
        request.setOutTradeNo(orderNo);
        request.setNotifyUrl(properties.getNotifyUrl());
        if (expireTime != null) {
            request.setTimeExpire(expireTime.atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        }

        Amount amount = new Amount();
        amount.setTotal(Math.toIntExact(amountFen));
        amount.setCurrency("CNY");
        request.setAmount(amount);

        Payer payer = new Payer();
        payer.setOpenid(payerOpenid);
        request.setPayer(payer);

        try {
            PrepayWithRequestPaymentResponse response = jsapiService.prepayWithRequestPayment(request);

            WxPayParams params = new WxPayParams();
            params.setAppId(response.getAppId());
            params.setTimeStamp(response.getTimeStamp());
            params.setNonceStr(response.getNonceStr());
            params.setPackageValue(response.getPackageVal());
            params.setSignType(response.getSignType());
            params.setPaySign(response.getPaySign());

            WxPayPrepayResult result = new WxPayPrepayResult();
            result.setPrepayId(extractPrepayId(response.getPackageVal()));
            result.setParams(params);

            // 日志脱敏：只记录订单号与 prepay 前缀，不记录完整签名与 openid
            log.info("微信支付统一下单成功 orderNo={} amount={} prepayId={}",
                    orderNo, amountFen, mask(result.getPrepayId()));
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // 不向上暴露微信原始报文（可能含敏感信息），但保留本地日志便于排查
            log.error("微信支付统一下单失败 orderNo={} err={}", orderNo, e.getMessage(), e);
            throw new BusinessException(ResultCode.ERROR, "发起支付失败，请稍后重试");
        }
    }

    /**
     * 主动查询微信订单状态（后台「异常重试」用。
     *
     * <p><b>为什么不直接把状态改成成功</b>：后台重试必须由三方真实状态驱动。
     * 若把「重试」实现成直接置为 PAID，等于人工伪造一笔交易 ——
     * 用户实际未付款却交付商品，属资金损失。
     *
     * <p><b>返回值语义</b>：
     * <ul>
     *   <li>查到订单 → 返回三方状态（含 SUCCESS / NOTPAY / CLOSED / PAYERROR 等）；</li>
     *   <li>订单不存在 / 网络异常 → 返回 null，由调用方保持原状态并提示。</li>
     * </ul>
     */
    @Override
    public PaymentQueryResult queryOrder(String orderNo) {
        if (!StringUtils.hasText(orderNo)) {
            return null;
        }
        QueryOrderByOutTradeNoRequest request = new QueryOrderByOutTradeNoRequest();
        request.setMchid(properties.getMchId());
        request.setOutTradeNo(orderNo);
        try {
            Transaction transaction = jsapiService.queryOrderByOutTradeNo(request);
            if (transaction == null) {
                return null;
            }
            if (!orderNo.equals(transaction.getOutTradeNo())
                    || !java.util.Objects.equals(properties.getMchId(), transaction.getMchid())
                    || !java.util.Objects.equals(properties.getAppId(), transaction.getAppid())
                    || transaction.getAmount() == null
                    || !"CNY".equals(transaction.getAmount().getCurrency())) {
                log.error("微信查单身份或币种不匹配，拒绝采信 orderNo={}", orderNo);
                return null;
            }
            Integer total = transaction.getAmount() == null ? null : transaction.getAmount().getTotal();
            return new PaymentQueryResult(
                    transaction.getTradeState() == null ? null : transaction.getTradeState().name(),
                    transaction.getTradeStateDesc(),
                    transaction.getTransactionId(),
                    total == null ? null : total.longValue(), transaction.getOutTradeNo(),
                    transaction.getAmount().getCurrency(), transaction.getMchid(), transaction.getAppid(),
                    transaction.getPayer() == null ? null : transaction.getPayer().getOpenid());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // 查不到订单（ORDER_NOT_EXIST）属于补偿流程的正常分支：
            // 记录告警级日志并返回 null，让后台保持原状态而不是抛错中断列表操作。
            log.warn("微信支付订单查询失败 orderNo={} err={}", orderNo, e.getMessage());
            return null;
        }
    }

    @Override
    public boolean closeOrder(String orderNo) {
        if (!StringUtils.hasText(orderNo)) return false;
        CloseOrderRequest request = new CloseOrderRequest();
        request.setMchid(properties.getMchId()); request.setOutTradeNo(orderNo);
        try {
            jsapiService.closeOrder(request);
            return true;
        } catch (Exception error) {
            // 包括 ORDERPAID：绝不能在不确定远端已关单时释放库存。
            log.warn("微信关单未确认成功 orderNo={}", orderNo);
            return false;
        }
    }

    @Override
    public RefundApplyResult refund(String orderNo, String refundNo, long amountFen,
                                   long originalTotalFen, String reason) {
        if (!StringUtils.hasText(orderNo) || !StringUtils.hasText(refundNo)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "退款参数缺失");
        }
        if (amountFen <= 0 || originalTotalFen < amountFen) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "退款金额必须大于 0");
        }

        CreateRequest request = new CreateRequest();
        request.setOutTradeNo(orderNo);
        request.setOutRefundNo(refundNo);
        if (StringUtils.hasText(reason)) {
            request.setReason(reason.trim());
        }
        // 证书/回调信息接入前 refundNotifyUrl 为空：此时不下发 notify_url，
        // 微信会回调商户平台里配置的默认退款通知地址。
        if (StringUtils.hasText(properties.getRefundNotifyUrl())) {
            request.setNotifyUrl(properties.getRefundNotifyUrl());
        }

        AmountReq amount = new AmountReq();
        amount.setRefund(amountFen);
        amount.setTotal(originalTotalFen);
        amount.setCurrency("CNY");
        request.setAmount(amount);

        try {
            Refund refund = refundService.create(request);
            if (refund == null || refund.getStatus() == null) {
                return new RefundApplyResult(false, null, "退款响应缺少确定状态，待查证", true);
            }
            // 受理成功：微信返回退款状态（PROCESSING 等），最终结果以退款结果通知为准
            return new RefundApplyResult(true, refund.getRefundId(), null);
        } catch (BusinessException e) {
            throw e;
        } catch (com.wechat.pay.java.core.exception.ServiceException error) {
            int status = error.getHttpStatusCode();
            boolean rejected = status >= 400 && status < 500 && status != 408 && status != 409
                    && status != 429 && StringUtils.hasText(error.getErrorCode())
                    && !"SYSTEM_ERROR".equals(error.getErrorCode());
            log.warn("微信退款请求未确认受理 orderNo={} refundNo={} httpStatus={} unknown={}",
                    orderNo, refundNo, status, !rejected);
            return new RefundApplyResult(false, null,
                    rejected ? "微信明确拒绝退款: " + error.getErrorCode() : "退款结果待查证", !rejected);
        } catch (Exception error) {
            // 超时、5xx、响应验签失败均可能已经扣款受理，必须保留原退款号继续查证。
            log.warn("微信退款结果不确定，保留原退款号查单 orderNo={} refundNo={}", orderNo, refundNo);
            return new RefundApplyResult(false, null, "退款结果待查证", true);
        }
    }
    @Override
    public String queryRefund(String orderNo, String refundNo) {
        return queryRefundStatus(orderNo,refundNo,null,null,false);
    }

    @Override
    public String queryRefundVerifiedAmount(String orderNo,String refundNo,long expectedAmount) {
        return queryRefundStatus(orderNo,refundNo,expectedAmount,expectedAmount,false);
    }

    @Override
    public String queryRefundVerifiedAmounts(String orderNo,String refundNo,long expectedAmount,long originalAmount) {
        return queryRefundStatus(orderNo,refundNo,expectedAmount,originalAmount,true);
    }

    private String queryRefundStatus(String orderNo,String refundNo,Long expectedAmount,Long originalAmount,boolean allowNotFound) {
        if (!StringUtils.hasText(orderNo) || !StringUtils.hasText(refundNo)) {
            return null;
        }
        QueryByOutRefundNoRequest request = new QueryByOutRefundNoRequest();
        request.setOutRefundNo(refundNo);
        try {
            Refund refund = refundService.queryByOutRefundNo(request);
            if (refund == null || refund.getStatus() == null || !orderNo.equals(refund.getOutTradeNo())
                    || !refundNo.equals(refund.getOutRefundNo())) {
                return null;
            }
            if(expectedAmount!=null && (refund.getAmount()==null || !originalAmount.equals(refund.getAmount().getTotal())
                    || !expectedAmount.equals(refund.getAmount().getRefund()) || !"CNY".equals(refund.getAmount().getCurrency()))) return null;
            return refund.getStatus().name();
        } catch(com.wechat.pay.java.core.exception.ServiceException error) {
            // 只有退款查询明确 RESOURCE_NOT_EXISTS 才允许原单原参数再次提交（微信退款最佳实践）。
            if(allowNotFound && error.getHttpStatusCode()==404 && "RESOURCE_NOT_EXISTS".equals(error.getErrorCode()))return "NOT_FOUND";
            log.warn("微信退款状态查询待核证 orderNo={} refundNo={}",orderNo,refundNo);
            return null;
        } catch (Exception e) {
            log.warn("微信退款状态查询失败 orderNo={} refundNo={} err={}",
                    orderNo, refundNo, e.getMessage());
            return null;
        }
    }


    @Override
    public boolean verifyCallback(String payload, String signature) {
        // 微信支付 APIv3 回调验签由 WxPayNotifyService 使用平台证书/公钥完成，
        // 不复用本方法（语义为内部网关的共享密钥 HMAC）
        throw new UnsupportedOperationException(
                "微信支付回调验签请使用 WxPayNotifyService，而非 PaymentGateway#verifyCallback");
    }

    /** 组装商品描述，兜底前缀并截断到微信限制长度 */
    private String buildDescription(String description) {
        String text = StringUtils.hasText(description) ? description.trim() : "订单支付";
        String prefix = StringUtils.hasText(properties.getDescriptionPrefix())
                ? properties.getDescriptionPrefix() : "";
        String full = prefix + text;
        return full.length() <= MAX_DESCRIPTION_LENGTH
                ? full
                : full.substring(0, MAX_DESCRIPTION_LENGTH);
    }

    /** 从 package（prepay_id=xxx）中取出 prepay_id；取不到时返回原串 */
    private String extractPrepayId(String packageValue) {
        if (!StringUtils.hasText(packageValue)) {
            return null;
        }
        int idx = packageValue.indexOf('=');
        return idx >= 0 ? packageValue.substring(idx + 1) : packageValue;
    }

    /** 脱敏：只保留前缀，避免完整 prepay_id 进日志 */
    private String mask(String value) {
        if (!StringUtils.hasText(value)) {
            return "-";
        }
        return value.length() <= 12 ? value : value.substring(0, 12) + "***";
    }
}
